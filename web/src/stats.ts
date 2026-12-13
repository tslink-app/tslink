import { STAGES, type DelayReport, type PaneStats, type Stage } from './protocol';
/** Fixed-size window of samples with percentiles. */
export class Samples {
  private buf: number[] = [];
  constructor(private max = 300) {}
  push(v: number): void {
    this.buf.push(v);
    if (this.buf.length > this.max) this.buf.splice(0, this.buf.length - this.max);
  }
  clear(): void { this.buf = []; }
  pct(p: number): number | null {
    if (!this.buf.length) return null;
    const s = Float64Array.from(this.buf).sort();
    return s[Math.min(s.length - 1, Math.floor(p * s.length))];
  }
}

/** A frame this much later than its phone timestamp says is a visible freeze. */
export const STALL_MS = 250;

/**
 * Gaps between drawn frames: the longest one (per stats window) and freezes,
 * frames drawn more than STALL_MS later than their phone timestamps say (a
 * still screen has a big gap in both and doesn't count).
 */
export class DrawGaps {
  private lastDraw = 0;
  /** Phone timestamp (µs) of the last drawn frame. */
  private lastPts = 0;
  maxGap: number | null = null;
  stalls = 0;

  /** A frame drawn at [now] (ms) with phone timestamp [pts] (µs); true for the first since reset. */
  draw(now: number, pts: number): boolean {
    const first = !this.lastDraw;
    if (!first) {
      const gap = now - this.lastDraw;
      this.maxGap = Math.max(this.maxGap ?? 0, gap);
      const ptsGapMs = (pts - this.lastPts) / 1000;
      if (gap - ptsGapMs > STALL_MS) this.stalls++;
    }
    this.lastDraw = now;
    this.lastPts = pts;
    return first;
  }

  /** Longest gap since the last call (rounded ms; null = fewer than two frames), then starts a new window. */
  takeMaxGapMs(): number | null {
    const g = this.maxGap === null ? null : Math.round(this.maxGap);
    this.maxGap = null;
    return g;
  }

  /** New session: freeze counting starts over. */
  reset(): void {
    this.lastDraw = 0;
    this.stalls = 0;
    this.maxGap = null;
  }
}

export const CLOCK_WINDOW_MS = 5000;
const MAX_DELAY_MS = 10_000;
const CLOCK_SLACK_MS = 10;

export class PhoneClock {
  private echoes: { sentMs: number; rttMs: number; offsetMs: number }[] = [];

  add(sentMs: number, receivedMs: number, phoneUs: number): void {
    const rttMs = receivedMs - sentMs;
    if (phoneUs <= 0 || rttMs < 0) return;
    while (this.echoes.length && this.echoes[0].sentMs <= sentMs - CLOCK_WINDOW_MS) this.echoes.shift();
    this.echoes.push({ sentMs, rttMs, offsetMs: phoneUs / 1000 - (sentMs + rttMs / 2) });
  }

  offsetMs(): number | null {
    if (!this.echoes.length) return null;
    return this.echoes.reduce((best, e) => (e.rttMs < best.rttMs ? e : best)).offsetMs;
  }
}

export function frameDelayMs(nowMs: number, offsetMs: number | null, phoneUs: number, slackMs = 0): number | null {
  if (offsetMs === null) return null;
  const d = nowMs + offsetMs - phoneUs / 1000;
  return d >= -slackMs && d <= MAX_DELAY_MS ? Math.max(0, d) : null;
}

export function phoneMs(ptsUs: number, sendUs: number): number | null {
  const d = (sendUs - ptsUs) / 1000;
  return d >= 0 && d <= MAX_DELAY_MS ? d : null;
}

export interface ReceivedFrame { ptsUs: number; sendUs: number; firstMs: number; atMs: number }

export const wallMs = () => performance.timeOrigin + performance.now();

export const mapStages = <T>(fn: (stage: Stage) => T) => Object.fromEntries(STAGES.map((k) => [k, fn(k)])) as Record<Stage, T>;

export function frameStages(f: ReceivedFrame, decodeAtMs: number, offsetMs: number | null): Record<Stage, number | null> {
  const phone = phoneMs(f.ptsUs, f.sendUs);
  if (!f.atMs) return { phone, first: null, rest: null, wait: null };
  return {
    phone,
    first: frameDelayMs(f.firstMs, offsetMs, f.sendUs, CLOCK_SLACK_MS),
    rest: f.atMs - f.firstMs,
    wait: decodeAtMs - f.atMs,
  };
}

const tenth = (v: number | null) => (v === null ? undefined : Math.round(v * 10) / 10);

export function delayReport(panes: PaneStats[]): DelayReport | null {
  let worst: PaneStats | null = null;
  for (const s of panes) if (s.delayP95 !== null && (worst === null || s.delayP95 > worst.delayP95!)) worst = s;
  if (!worst) return null;
  const stages = mapStages((k) => tenth(worst.stages[k].p95));
  return { t: 'delay', p95: tenth(worst.delayP95)!, fps: worst.fps, stalls: worst.stalls, dec: tenth(worst.decodeP95), ...stages };
}
