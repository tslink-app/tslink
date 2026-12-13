import { describe, expect, it } from 'vitest';
import { CLOCK_WINDOW_MS, delayReport, DrawGaps, frameDelayMs, frameStages, linkMs, PhoneClock, phoneMs, STALL_MS } from './stats';

const FRAME_MS = 1000 / 60;

describe('DrawGaps', () => {
  it('first draw after creation or reset is reported, then not', () => {
    const g = new DrawGaps();
    expect(g.draw(1000, 0)).toBe(true);
    expect(g.draw(1016, 16_000)).toBe(false);
    g.reset();
    expect(g.draw(5000, 999_000)).toBe(true);
    expect(g.maxGap).toBeNull(); // no gap across a reset
  });

  it('normal 60 fps: no stalls, max gap one frame', () => {
    const g = new DrawGaps();
    for (let i = 0; i < 120; i++) g.draw(100 + i * FRAME_MS, i * FRAME_MS * 1000);
    expect(g.stalls).toBe(0);
    expect(g.maxGap).toBeCloseTo(FRAME_MS);
  });

  it('static screen: a big gap in both draw and phone time is no stall', () => {
    const g = new DrawGaps();
    g.draw(100, 0);
    g.draw(5100, 5_000_000); // nothing sent for 5 s
    g.draw(5130, 5_010_000); // a little jitter
    expect(g.stalls).toBe(0);
    expect(g.maxGap).toBe(5000);
  });

  it('a real freeze: frames drawn much later than they were made', () => {
    const g = new DrawGaps();
    g.draw(100, 0);
    g.draw(100 + FRAME_MS + 400, FRAME_MS * 1000);
    expect(g.stalls).toBe(1);
    expect(g.maxGap).toBeCloseTo(FRAME_MS + 400);
  });

  it('the threshold is strictly over STALL_MS', () => {
    const g = new DrawGaps();
    g.draw(100, 0);
    g.draw(100 + STALL_MS, 0);
    expect(g.stalls).toBe(0);
    g.draw(100 + 2 * STALL_MS + 1, 0);
    expect(g.stalls).toBe(1);
  });

  it('reset clears stalls and max gap', () => {
    const g = new DrawGaps();
    g.draw(100, 0);
    g.draw(1000, 0);
    expect(g.stalls).toBe(1);
    g.reset();
    expect(g.stalls).toBe(0);
    expect(g.maxGap).toBeNull();
    g.draw(2000, 0);
    g.draw(2000 + FRAME_MS, FRAME_MS * 1000);
    expect(g.stalls).toBe(0);
  });
});

describe('PhoneClock', () => {
  it('has no offset before the first clock echo', () => {
    expect(new PhoneClock().offsetMs()).toBeNull();
  });

  it('maps the phone clock to the car clock from the fastest echo', () => {
    const c = new PhoneClock();
    c.add(1000, 1010, 5_000_005_000);
    c.add(1100, 1102, 5_000_100_001);
    c.add(1200, 1240, 5_000_220_000);
    expect(c.offsetMs()).toBeCloseTo(5_000_100.001 - 1101, 6);
  });

  it('forgets echoes older than the window', () => {
    const c = new PhoneClock();
    c.add(1000, 1001, 5_000_000_500);
    c.add(1000 + CLOCK_WINDOW_MS + 100, 1000 + CLOCK_WINDOW_MS + 110, 6_000_000_000);
    expect(c.offsetMs()).toBeCloseTo(6_000_000 - (1000 + CLOCK_WINDOW_MS + 105), 6);
  });

  it('ignores echoes without a phone clock or arriving before they were sent', () => {
    const c = new PhoneClock();
    c.add(1000, 1010, 0);
    c.add(1000, 990, 5_000_000_000);
    expect(c.offsetMs()).toBeNull();
  });

});

describe('frameDelayMs', () => {
  it('is the time from capture on the phone to now on the car', () => {
    const offset = 5_000_000 - 1000;
    expect(frameDelayMs(1030, offset, 4_999_990_000)).toBeCloseTo(40, 6);
  });

  it('is null without a clock or when out of range', () => {
    expect(frameDelayMs(1030, null, 4_999_990_000)).toBeNull();
    expect(frameDelayMs(1030, 5_000_000 - 1000, 5_000_100_000)).toBeNull();
    expect(frameDelayMs(1030, 5_000_000 - 1000, 4_000_000_000)).toBeNull();
  });
});

describe('delayReport', () => {
  it('is the worst pane, to a tenth of a ms', () => {
    expect(delayReport([12.34, null, 40.06])).toBe(40.1);
  });

  it('is null when no pane drew a frame', () => {
    expect(delayReport([null, null])).toBeNull();
    expect(delayReport([])).toBeNull();
  });
});

describe('phoneMs', () => {
  it('capture to written on the phone, same clock', () => {
    expect(phoneMs(1_000_000, 1_009_500)).toBe(9.5);
  });

  it('an older phone sends time since session start: ignored', () => {
    expect(phoneMs(5_000_000_000, 1_000)).toBeNull();
  });
});

describe('linkMs', () => {
  it('sent to received through the clock offset', () => {
    expect(linkMs(1_000, 5, 1_000_000)).toBe(5);
  });

  it('a few ms below zero is clock error: counted as 0', () => {
    expect(linkMs(1_000, -4, 1_000_000)).toBe(0);
  });

  it('far off or no clock: ignored', () => {
    expect(linkMs(1_000, -50, 1_000_000)).toBeNull();
    expect(linkMs(1_000, null, 1_000_000)).toBeNull();
  });
});

describe('frameStages', () => {
  const f = { ptsUs: 1_000_000, sendUs: 1_009_000, firstMs: 5_000, atMs: 5_003 };

  it('splits capture to decode() into phone, first byte, rest and wait', () => {
    expect(frameStages(f, 5_004, 1_009 - 4_995)).toEqual({ phone: 9, first: 5, rest: 3, wait: 1 });
  });

  it('demo frames carry no receive times: only the phone stage', () => {
    expect(frameStages({ ...f, firstMs: 0, atMs: 0 }, 5_004, 14)).toEqual({ phone: 9, first: null, rest: null, wait: null });
  });

  it('no clock offset yet: no first byte', () => {
    expect(frameStages(f, 5_004, null).first).toBeNull();
  });
});
