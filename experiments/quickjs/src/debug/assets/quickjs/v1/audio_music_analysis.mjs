import { BIN_HZ } from './audio_analyzer.mjs';

export class MusicAnalysis {
  constructor() {
    this.reset();
  }

  reset() {
    this.previous = null;
    this.background = 0;
    this.lastAccent = -Infinity;
  }

  update(result, timeMs, { silenceDbfs = -65, sensitivity = 1, accentIntervalMs = 180 } = {}) {
    if (!Number.isFinite(timeMs) || timeMs <= (this.previous?.timeMs ?? -Infinity))
      return null;
    const silent = result.rmsDbfs <= silenceDbfs;
    const intensity = silent ? 0 : Math.min(1, 10 ** (result.rmsDbfs / 20));
    const bands = [0, 0, 0];
    for (let bin = 1; bin < result.spectrum.length && bin * BIN_HZ <= 8000; bin++) {
      const hz = bin * BIN_HZ;
      bands[hz <= 180 ? 0 : hz <= 2000 ? 1 : 2] += 10 ** (result.spectrum[bin] / 10);
    }
    const energy = bands.map(Math.sqrt);
    let accentStrength = 0;
    if (this.previous) {
      const rise = (value, previous) => Math.max(0, value - previous);
      const flux = 1.6 * rise(energy[0], this.previous.energy[0]) +
        0.6 * rise(energy[1], this.previous.energy[1]) +
        0.35 * rise(energy[2], this.previous.energy[2]) +
        rise(intensity, this.previous.intensity);
      const threshold = Math.max(0.035, this.background * 3);
      if (!silent && flux * sensitivity > threshold && timeMs - this.lastAccent >= accentIntervalMs) {
        accentStrength = Math.min(1, (flux * sensitivity - threshold) / 0.35);
        this.lastAccent = timeMs;
      }
      const elapsed = timeMs - this.previous.timeMs;
      this.background += (flux - this.background) * -Math.expm1(-elapsed / 350);
    }
    this.previous = { energy, intensity, timeMs };
    const dominantHz = !silent && Number.isFinite(result.dominantHz) && result.dominantHz > 0
      ? result.dominantHz : null;
    return { timeMs, intensity, silent, dominantHz, accentStrength };
  }
}
