import { RATE } from './audio_protocol.mjs';

export const SIZE = 2048;
export const HOP = SIZE / 2;
export const BIN_HZ = RATE / SIZE;
export const dbfs = amplitude => 20 * Math.log10(amplitude);
const hannWindow = Float64Array.from({ length: SIZE }, (_, i) =>
  (1 - Math.cos(2 * Math.PI * i / (SIZE - 1))) / 2);
const windowSum = hannWindow.reduce((sum, value) => sum + value, 0);

function fft(real, imag) {
  for (let i = 1, reversed = 0; i < SIZE; i++) {
    let bit = SIZE >> 1;
    for (; reversed & bit; bit >>= 1) reversed ^= bit;
    reversed ^= bit;
    if (i < reversed) [real[i], real[reversed]] = [real[reversed], real[i]];
  }
  for (let width = 2; width <= SIZE; width *= 2) {
    for (let k = 0; k < width / 2; k++) {
      const angle = -2 * Math.PI * k / width;
      const cos = Math.cos(angle), sin = Math.sin(angle);
      for (let i = k; i < SIZE; i += width) {
        const j = i + width / 2;
        const r = real[j] * cos - imag[j] * sin;
        const q = real[j] * sin + imag[j] * cos;
        real[j] = real[i] - r;
        imag[j] = imag[i] - q;
        real[i] += r;
        imag[i] += q;
      }
    }
  }
}

export function analyze(signal) {
  if (signal.length !== SIZE) throw RangeError('Invalid FFT window size');
  let squareSum = 0, peak = 0;
  const real = Float64Array.from(signal, (sample, i) => {
    squareSum += sample * sample;
    peak = Math.max(peak, Math.abs(sample));
    return sample * hannWindow[i];
  });
  const imag = new Float64Array(SIZE);
  fft(real, imag);
  let dominantBin = 0;
  const amplitudes = Float64Array.from({ length: SIZE / 2 + 1 }, (_, i) =>
    Math.hypot(real[i], imag[i]) * (i === 0 || i === SIZE / 2 ? 1 : 2) / windowSum);
  // Exclude DC. A constant signal has no AC peak.
  if (signal.some(sample => sample !== signal[0])) {
    for (let i = 1; i < amplitudes.length; i++) {
      if (amplitudes[i] > amplitudes[dominantBin] || dominantBin === 0) dominantBin = i;
    }
  }
  return {
    signal: Float32Array.from(signal), rmsDbfs: dbfs(Math.sqrt(squareSum / SIZE)),
    peakDbfs: dbfs(peak), spectrum: amplitudes.map(dbfs),
    dominantHz: dominantBin ? dominantBin * BIN_HZ : null
  };
}

export class AudioAnalyzer {
  constructor() {
    this.buffer = new Float32Array(SIZE);
    this.reset();
  }

  reset() {
    this.length = 0;
    this.previous = null;
    this.result = null;
  }

  accept(block, onWindow) {
    if (block.discontinuity || block.session !== this.previous?.session ||
        block.sequence !== this.previous.sequence + 1 || block.state !== 'running') this.reset();
    this.previous = { session: block.session, sequence: block.sequence };
    if (block.state !== 'running') return;
    for (let index = 0; index < block.samples.length; index++) {
      this.buffer[this.length++] = block.samples[index];
      if (this.length === SIZE) {
        this.result = analyze(this.buffer);
        this.buffer.copyWithin(0, HOP);
        this.length = HOP;
        if (onWindow) onWindow(this.result, BigInt(block.position ?? 0) + BigInt(index + 1));
      }
    }
  }
}
