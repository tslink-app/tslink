// Decode worker: per-pane sequencing (Reorderer), WebCodecs decode and
// drawing to an OffscreenCanvas. Everything on the hot path runs here so the
// main thread (UI, touch) can't stall it and vice versa.

import { codecString, spsBytes, type Codec } from './h26x';
import {
  FLAG_KEY, HEADER_LEN, KIND_VIDEO, parseHeader, parseHeaderPrefix,
  type FromWorker, type PaneStats, type ToWorker,
} from './protocol';
import { Reorderer } from './reorder';
import { delayReport, DrawGaps, frameDelayMs, linkMs, phoneMs, Samples } from './stats';

const scope = self as unknown as {
  postMessage(m: FromWorker): void;
  onmessage: ((e: MessageEvent<ToWorker>) => void) | null;
};
const post = (m: FromWorker) => scope.postMessage(m);
const log = (text: string) => post({ type: 'log', text });

interface Frame { au: Uint8Array; key: boolean; ptsUs: number; sendUs: number; firstMs: number; atMs: number }

class PaneDecoder {
  private ctx: OffscreenCanvasRenderingContext2D | null = null;
  private canvas: OffscreenCanvas | null = null;
  private codec: Codec = 'h264';
  private hintW = 0;
  private hintH = 0;

  private decoder: VideoDecoder | null = null;
  private configKey = '';
  private codecStr: string | null = null;

  readonly seq: Reorderer<Frame>;

  // Drawing: only the newest decoded frame is drawn.
  private latest: VideoFrame | null = null;
  private drawScheduled = false;
  private decodeCalls = new Map<number, number>(); // timestamp -> performance.now() at decode()

  // Stats.
  private drawn = 0;
  private gaps = new DrawGaps();
  private decodeMs = new Samples(120);
  private delayMs = new Samples(120);
  private phoneMs = new Samples(120);
  private firstMs = new Samples(120);
  private restMs = new Samples(120);
  private waitMs = new Samples(120);
  private droppedDecoded = 0;
  private errors = 0;
  private width = 0;
  private height = 0;

  constructor(readonly id: number) {
    this.seq = new Reorderer<Frame>({
      now: () => performance.now(),
      emit: (_seq, f) => this.decode(f),
      requestKeyframe: () => post({ type: 'keyframe', pane: id }),
      log: (t) => log(`pane ${id}: ${t}`),
    });
  }

  setCanvas(c: OffscreenCanvas) {
    this.canvas = c;
    this.ctx = c.getContext('2d', { alpha: false, desynchronized: true });
  }

  setFormat(w: number, h: number, codec: Codec) {
    if (codec === this.codec && w === this.hintW && h === this.hintH) return;
    this.hintW = w;
    this.hintH = h;
    this.codec = codec;
    this.configKey = '';
    // The phone recreates the encoder (its seq may restart): start over at its next keyframe.
    this.seq.resync(true);
  }

  private decode(f: Frame) {
    if (f.key && !this.ensureDecoder(f.au)) { this.seq.resync(); return; }
    const d = this.decoder;
    if (!d || d.state !== 'configured') { this.seq.resync(); return; }
    const now = performance.now();
    this.decodeCalls.set(f.ptsUs, now);
    if (f.atMs) {
      this.waitMs.push(performance.timeOrigin + now - f.atMs);
      this.restMs.push(f.atMs - f.firstMs);
      const first = linkMs(f.firstMs, clockOffsetMs, f.sendUs);
      if (first !== null) this.firstMs.push(first);
    }
    const phone = phoneMs(f.ptsUs, f.sendUs);
    if (phone !== null) this.phoneMs.push(phone);
    try {
      d.decode(new EncodedVideoChunk({ type: f.key ? 'key' : 'delta', timestamp: f.ptsUs, data: f.au }));
    } catch (e) {
      this.decodeCalls.delete(f.ptsUs);
      this.fail(`decode() threw: ${(e as Error).message}`);
      this.seq.resync();
    }
  }

  private fail(text: string) {
    this.errors++;
    // Main logs it (console + debug overlay).
    post({ type: 'decodeError', pane: this.id, codec: this.codec, text });
  }

  /** (Re)configure from the keyframe's SPS when the codec string or SPS (size) changes. */
  private ensureDecoder(au: Uint8Array): boolean {
    const cs = codecString(au, this.codec);
    const sps = spsBytes(au, this.codec);
    if (!cs || !sps) {
      if (this.decoder?.state === 'configured') return true; // keyframe without SPS: keep config
      log(`pane ${this.id}: keyframe without SPS`);
      return false;
    }
    const key = `${cs}|${sps.join(',')}`;
    if (this.decoder?.state === 'configured' && key === this.configKey) return true;
    if (typeof VideoDecoder === 'undefined') {
      if (!this.errors) this.fail('this browser has no VideoDecoder (WebCodecs)');
      return false;
    }
    if (!this.decoder || this.decoder.state === 'closed') {
      this.decoder = new VideoDecoder({
        output: (frame) => this.onDecoded(frame),
        error: (e) => {
          this.configKey = '';
          this.fail(`decoder error: ${e.message}`);
          this.seq.resync();
        },
      });
    }
    const config: VideoDecoderConfig = { codec: cs, optimizeForLatency: true };
    if (this.hintW && this.hintH) { config.codedWidth = this.hintW; config.codedHeight = this.hintH; }
    // No `description`: the stream is Annex B with parameter sets in-band.
    try {
      this.decoder.configure(config);
    } catch (e) {
      this.fail(`configure(${cs}) failed: ${(e as Error).message}`);
      return false;
    }
    this.configKey = key;
    this.codecStr = cs;
    log(`pane ${this.id}: decoder ${cs}`);
    return true;
  }

  private onDecoded(frame: VideoFrame) {
    const t0 = this.decodeCalls.get(frame.timestamp);
    if (t0 !== undefined) {
      this.decodeCalls.delete(frame.timestamp);
      this.decodeMs.push(performance.now() - t0);
    }
    const delay = frameDelayMs(performance.timeOrigin + performance.now(), clockOffsetMs, frame.timestamp);
    if (delay !== null) this.delayMs.push(delay);
    if (this.decodeCalls.size > 300) this.decodeCalls.clear(); // never leak on errors
    if (this.latest) { this.latest.close(); this.droppedDecoded++; }
    this.latest = frame;
    if (!this.drawScheduled) {
      this.drawScheduled = true;
      drawQueue.add(this);
      drawPort.postMessage(0);
    }
  }

  draw() {
    this.drawScheduled = false;
    const f = this.latest;
    this.latest = null;
    if (!f) return;
    const c = this.canvas;
    if (c && this.ctx) {
      if (c.width !== f.displayWidth || c.height !== f.displayHeight) {
        c.width = f.displayWidth;
        c.height = f.displayHeight;
      }
      this.ctx.drawImage(f, 0, 0);
      this.drawn++;
      if (this.gaps.draw(performance.now(), f.timestamp)) post({ type: 'firstDraw', pane: this.id });
    }
    this.width = f.displayWidth;
    this.height = f.displayHeight;
    f.close();
  }

  /** New session: sequence numbers restart; freeze counting starts over. */
  reset() {
    this.seq.reset();
    this.gaps.reset();
    for (const w of [this.delayMs, this.phoneMs, this.firstMs, this.restMs, this.waitMs, this.decodeMs]) w.clear();
  }

  stats(): PaneStats {
    const s: PaneStats = {
      pane: this.id,
      fps: this.drawn,
      decodeP50: this.decodeMs.pct(0.5),
      decodeP95: this.decodeMs.pct(0.95),
      delayP50: this.delayMs.pct(0.5),
      delayP95: this.delayMs.pct(0.95),
      phoneP50: this.phoneMs.pct(0.5),
      phoneP95: this.phoneMs.pct(0.95),
      firstP50: this.firstMs.pct(0.5),
      firstP95: this.firstMs.pct(0.95),
      restP50: this.restMs.pct(0.5),
      restP95: this.restMs.pct(0.95),
      waitP50: this.waitMs.pct(0.5),
      waitP95: this.waitMs.pct(0.95),
      droppedDecoded: this.droppedDecoded,
      droppedEncoded: this.seq.dropped,
      codec: this.codecStr,
      width: this.width,
      height: this.height,
      queue: this.decoder?.decodeQueueSize ?? 0,
      errors: this.errors,
      waitingKey: this.seq.syncing,
      maxGapMs: this.gaps.takeMaxGapMs(),
      stalls: this.gaps.stalls,
    };
    this.drawn = 0;
    for (const w of [this.delayMs, this.phoneMs, this.firstMs, this.restMs, this.waitMs, this.decodeMs]) w.clear();
    return s;
  }
}

// Draws run as a separate task (MessageChannel) after decoder outputs, so a
// burst of outputs collapses into one draw of the newest frame.
const drawQueue = new Set<PaneDecoder>();
let clockOffsetMs: number | null = null;
const drawChannel = new MessageChannel();
const drawPort = drawChannel.port2;
drawChannel.port1.onmessage = () => {
  const list = [...drawQueue];
  drawQueue.clear();
  for (const p of list) p.draw();
};

const panes = new Map<number, PaneDecoder>();
const pane = (id: number) => {
  let p = panes.get(id);
  if (!p) { p = new PaneDecoder(id); panes.set(id, p); }
  return p;
};

scope.onmessage = (e) => {
  const m = e.data;
  switch (m.type) {
    case 'canvas': pane(m.pane).setCanvas(m.canvas); break;
    case 'reset': panes.forEach((p) => p.reset()); break;
    case 'clock': clockOffsetMs = m.offsetMs; break;
    case 'pane': pane(m.pane).setFormat(m.w, m.h, m.codec); break;
    case 'frame': {
      const b = new Uint8Array(m.buf);
      const h = parseHeader(b);
      if (!h || h.kind !== KIND_VIDEO) return;
      pane(h.pane).seq.push(h.seq, { au: b.subarray(HEADER_LEN), key: (h.flags & FLAG_KEY) !== 0, ptsUs: h.ptsUs, sendUs: h.sendUs, firstMs: m.firstMs, atMs: m.atMs });
      break;
    }
    case 'lost': {
      const h = parseHeaderPrefix(new Uint8Array(m.buf));
      if (h && h.kind === KIND_VIDEO) pane(h.pane).seq.lost(h.seq);
      break;
    }
  }
};

setInterval(() => panes.forEach((p) => p.seq.tick()), 50);
setInterval(() => {
  const all = [...panes.values()].map((p) => p.stats());
  all.forEach((stats) => post({ type: 'stats', stats }));
  post({ type: 'delay', p95: delayReport(all.map((s) => s.delayP95)) });
}, 1000);
