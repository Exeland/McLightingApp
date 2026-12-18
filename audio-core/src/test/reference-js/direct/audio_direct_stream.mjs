import { MOD_SPEED, MOD_BRIGHTNESS, MOD_COLOR } from './audio_modulator.mjs';

// Project the DSP output onto the immutable mask agreed at session opening.
export function directSnapshot(result, mask = result.mask) {
  if (!Number.isInteger(mask) || mask < 1 || mask > 7 || result.mask !== mask)
    throw new RangeError('Direct session mask');
  const { speed, brightness, r, g, b } = result;
  const snapshot = {};
  if (mask & MOD_SPEED) snapshot.speed = speed;
  if (mask & MOD_BRIGHTNESS) snapshot.brightness = brightness;
  if (mask & MOD_COLOR) snapshot.color = { r, g, b };
  return snapshot;
}

// A single latest snapshot, with no transport acknowledgements or retry queue.
// Use one monotonic clock for PCM arrival and send ticks.
export class DirectCadence {
  constructor(hz, pcmTimeoutMs = 250) {
    if (![10, 25, 50].includes(hz) || !Number.isFinite(pcmTimeoutMs) || pcmTimeoutMs <= 0)
      throw new RangeError('Direct cadence settings');
    this.interval = 1000 / hz;
    this.pcmTimeoutMs = pcmTimeoutMs;
    this.stop();
  }

  start() {
    this.stop();
    this.running = true;
  }

  pcm(now) {
    if (!this.running) return;
    if (now - this.lastPcm >= this.pcmTimeoutMs) this.stop();
    else this.lastPcm = now;
  }

  update(snapshot) {
    if (this.running) this.latest = snapshot;
  }

  tick(now, send) {
    if (!this.running) return;
    if (now - this.lastPcm >= this.pcmTimeoutMs) {
      this.stop();
      return;
    }
    if (this.lastPcm === Infinity || !this.latest || now < this.next) return;
    this.next = this.next === -Infinity ? now + this.interval :
      this.next + (Math.floor((now - this.next) / this.interval) + 1) * this.interval;
    send(this.latest);
  }

  stop() {
    this.running = false;
    this.lastPcm = Infinity;
    this.next = -Infinity;
    this.latest = null;
  }
}
