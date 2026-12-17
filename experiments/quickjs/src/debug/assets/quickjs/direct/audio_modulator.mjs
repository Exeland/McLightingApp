export const MOD_SPEED = 1;
export const MOD_BRIGHTNESS = 2;
export const MOD_COLOR = 4;

const modulationDefaults = Object.freeze({
  mask: 7, sensitivity: 1, minBrightness: 0, maxBrightness: 255,
  minSpeed: 0, maxSpeed: 255, attackMs: 35, releaseMs: 200,
  speedMs: 120, colorMs: 150, peakMix: 0.25, silenceDbfs: -65,
  minHz: 50, maxHz: 8000, maxAgeMs: 250
});
const modClamp = n => Math.min(1, Math.max(0, n));
const modBlend = (from, to, elapsed, tau) =>
  tau === 0 ? to : from + (to - from) * -Math.expm1(-elapsed / tau);
const modAmplitude = db => 10 ** (db / 20);
const modValidDb = db => db === -Infinity || Number.isFinite(db) && db <= 0;

function modRgb(hue) {
  const channel = offset => {
    const sector = (offset + hue / 60) % 6;
    return Math.round(255 * (1 - Math.max(0, Math.min(sector, 4 - sector, 1))));
  };
  return { r: channel(5), g: channel(3), b: channel(1) };
}

export function frequencyHue(hz, minHz = 50, maxHz = 8000) {
  return 300 * modClamp((Math.log(hz) - Math.log(minHz)) / (Math.log(maxHz) - Math.log(minHz)));
}

export function frequencyColor(hz) {
  return modRgb(frequencyHue(hz));
}

export class AudioModulator {
  constructor(options = {}) {
    this.settings = modulationDefaults;
    this.configure(options);
    this.reset();
  }

  configure(options) {
    for (const key of Object.keys(options)) {
      if (!Object.hasOwn(modulationDefaults, key) || !Number.isFinite(options[key]))
        throw RangeError('Invalid modulation option: ' + key);
    }
    const config = { ...this.settings, ...options };
    for (const key of ['minBrightness', 'maxBrightness', 'minSpeed', 'maxSpeed']) {
      if (!Number.isInteger(config[key]) || config[key] < 0 || config[key] > 255)
        throw RangeError('Invalid modulation limit: ' + key);
    }
    if (!Number.isInteger(config.mask) || config.mask < 0 || config.mask > 7 ||
        config.minBrightness > config.maxBrightness || config.minSpeed > config.maxSpeed ||
        config.sensitivity < 0 || config.attackMs < 0 || config.releaseMs < 0 ||
        config.speedMs < 0 || config.colorMs < 0 || config.peakMix < 0 || config.peakMix > 1 ||
        config.silenceDbfs > 0 || config.minHz <= 0 || config.maxHz <= config.minHz ||
        config.maxAgeMs <= 0)
      throw RangeError('Invalid modulation settings');
    this.settings = Object.freeze(config);
  }

  reset() {
    this.session = null;
    this.time = null;
    this.level = 0;
    this.motion = 0;
    this.hue = null;
  }

  snapshot(fresh = false) {
    const c = this.settings;
    return {
      mask: c.mask,
      speed: Math.round(c.minSpeed + this.motion * (c.maxSpeed - c.minSpeed)),
      brightness: Math.round(c.minBrightness + this.level * (c.maxBrightness - c.minBrightness)),
      ...modRgb(this.hue ?? 0), fresh
    };
  }

  update(result, { session, timeMs, nowMs = timeMs, discontinuity = false,
    frequencyValid = true } = {}) {
    const c = this.settings;
    if (!(typeof session === 'string' && session.length || Number.isSafeInteger(session)) ||
        !Number.isFinite(timeMs) || !Number.isFinite(nowMs) ||
        timeMs < 0 || nowMs < timeMs || nowMs - timeMs >= c.maxAgeMs ||
        typeof discontinuity !== 'boolean' || typeof frequencyValid !== 'boolean')
      return this.snapshot();
    if (session === this.session && this.time !== null && timeMs <= this.time)
      return this.snapshot();
    if (discontinuity || session !== this.session) this.reset();
    this.session = session;
    if (!result || !modValidDb(result.rmsDbfs) || !modValidDb(result.peakDbfs) ||
        result.peakDbfs < result.rmsDbfs ||
        !(result.dominantHz === null || Number.isFinite(result.dominantHz) && result.dominantHz > 0))
      return this.snapshot();
    const elapsed = this.time === null ? 0 : timeMs - this.time;
    const silent = result.rmsDbfs <= c.silenceDbfs;
    const intensity = silent ? 0 : modClamp(modAmplitude(result.rmsDbfs) * c.sensitivity);
    const peak = silent ? 0 : modClamp(modAmplitude(result.peakDbfs) * c.sensitivity);
    const target = intensity + (peak - intensity) * c.peakMix;
    this.level = this.time === null ? target : modBlend(this.level, target, elapsed,
      target > this.level ? c.attackMs : c.releaseMs);
    this.motion = this.time === null ? intensity : modBlend(this.motion, intensity, elapsed, c.speedMs);
    if (!silent && frequencyValid && result.dominantHz !== null) {
      const hue = frequencyHue(result.dominantHz, c.minHz, c.maxHz);
      // The sweep is linear in hue and stops at 300°, so its ends stay distinct.
      this.hue = this.hue === null ? hue : modBlend(this.hue, hue, elapsed, c.colorMs);
    }
    this.time = timeMs;
    return this.snapshot(true);
  }
}
