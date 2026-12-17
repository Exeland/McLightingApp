'use strict';
{
const SIZE = 2048;
const HOP = SIZE / 2;
const BIN_HZ = 48000 / SIZE;
const dbfs = amplitude => 20 * Math.log10(amplitude);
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

function analyze(signal, work) {
  if (signal.length !== SIZE) throw RangeError('Invalid FFT window size');
  let squareSum = 0, peak = 0;
  const { real, imag, spectrum, waveform, result } = work;
  for (let i = 0; i < SIZE; i++) {
    const sample = signal[i];
    waveform[i] = sample;
    squareSum += sample * sample;
    peak = Math.max(peak, Math.abs(sample));
    real[i] = sample * hannWindow[i];
  }
  imag.fill(0);
  fft(real, imag);
  let dominantBin = 0, strongest = 0;
  const constant = signal.every(sample => sample === signal[0]);
  for (let i = 0; i < spectrum.length; i++) {
    const amplitude = Math.hypot(real[i], imag[i]) * (i === 0 || i === SIZE / 2 ? 1 : 2) / windowSum;
    spectrum[i] = dbfs(amplitude);
    if (!constant && i > 0 && amplitude > strongest) {
      strongest = amplitude;
      dominantBin = i;
    }
  }
  result.rmsDbfs = dbfs(Math.sqrt(squareSum / SIZE));
  result.peakDbfs = dbfs(peak);
  result.dominantHz = dominantBin ? dominantBin * BIN_HZ : null;
  return result;
}

class AudioAnalyzer {
  constructor() {
    this.buffer = new Float32Array(SIZE);
    const waveform = new Float32Array(SIZE), spectrum = new Float64Array(SIZE / 2 + 1);
    this.work = {
      real: new Float64Array(SIZE), imag: new Float64Array(SIZE), waveform, spectrum,
      result: { signal: waveform, spectrum, rmsDbfs: null, peakDbfs: null, dominantHz: null }
    };
    this.windows = 0;
    this.reset();
  }

  reset() {
    this.length = 0;
    this.previous = null;
    this.result = null;
  }

  accept(block) {
    if (block.discontinuity || block.session !== this.previous?.session ||
        block.sequence !== this.previous.sequence + 1 || block.state !== 'running') this.reset();
    this.previous = { session: block.session, sequence: block.sequence };
    if (block.state !== 'running') return;
    for (const sample of block.samples) {
      this.buffer[this.length++] = sample;
      if (this.length === SIZE) {
        this.result = analyze(this.buffer, this.work);
        this.windows++;
        this.buffer.copyWithin(0, HOP);
        this.length = HOP;
      }
    }
  }
}
 globalThis.AudioDsp = { AudioAnalyzer };
}
