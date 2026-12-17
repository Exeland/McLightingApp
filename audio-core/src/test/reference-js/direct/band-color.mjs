import { BIN_HZ } from '../audio_analyzer.mjs';

const edges = [50, 250, 2000, 8000].map(hz => Math.ceil(hz / BIN_HZ));

export class BandColor {
  constructor({ silenceDbfs = -65, colorMs = 150 } = {}) {
    this.silenceDbfs = silenceDbfs;
    this.colorMs = colorMs;
    this.reset();
  }

  reset() {
    this.session = null;
    this.time = null;
    this.mix = null;
  }

  update(result, session, timeMs) {
    if (session !== this.session) this.reset();
    this.session = session;
    const elapsed = this.time === null ? 0 : timeMs - this.time;
    this.time = timeMs;
    if (result.rmsDbfs > this.silenceDbfs && result.spectrum) {
      const energy = edges.slice(0, -1).map((first, band) => {
        let sum = 0;
        for (let bin = first; bin < edges[band + 1]; bin++) {
          sum += 10 ** (result.spectrum[bin] / 10);
        }
        return sum;
      });
      const total = energy[0] + energy[1] + energy[2];
      if (Number.isFinite(total) && total > 0) {
        const target = energy.map(value => value / total);
        const alpha = this.colorMs === 0 ? 1 : -Math.expm1(-elapsed / this.colorMs);
        this.mix = this.mix?.map((value, i) => value + alpha * (target[i] - value)) ?? target;
      }
    }
    if (!this.mix) return { r: 255, g: 0, b: 0 };
    const scale = 255 / Math.max(...this.mix);
    const [r, g, b] = this.mix.map(value => Math.round(value * scale));
    return { r, g, b };
  }
}
