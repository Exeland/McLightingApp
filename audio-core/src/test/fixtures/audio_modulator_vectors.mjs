// null dBFS encodes analyzer silence (-Infinity).
export const modulationVectors = {
  settings: { sensitivity: 1, attackMs: 0, releaseMs: 0, speedMs: 0, colorMs: 0 },
  steps: [
    { time: 0,  db: [null, null], hz: null, expected: [7, 0, 0, 255, 0, 0, true] },
    { time: 20, db: [0, 0], hz: 50, expected: [7, 255, 255, 255, 0, 0, true] },
    { time: 40, db: [-20, 0], hz: 8000, expected: [7, 26, 83, 255, 0, 255, true] },
    { time: 60, db: [null, null], hz: null, expected: [7, 0, 0, 255, 0, 255, true] },
    { time: 60, db: [0, 0], hz: 50, expected: [7, 0, 0, 255, 0, 255, false] },
    { time: 80, db: [0, 0], hz: 50, now: 330, expected: [7, 0, 0, 255, 0, 255, false] },
    { time: 100, db: [-6, -6], hz: null, gap: true, expected: [7, 128, 128, 255, 0, 0, true] }
  ]
};
