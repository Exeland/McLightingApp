import { frequencyColor } from './audio_modulator.mjs';

export const LOCAL_DEFAULTS = Object.freeze({
  speed: true, brightness: false, color: false, overlap: false,
  minSpeed: 32, maxSpeed: 180, fixedSpeed: null, minBrightness: 0, maxBrightness: 255,
  speedPeak: 75, brightnessPeak: 64, attackMs: 60, holdMs: 30, releaseMs: 180,
  accentIntervalMs: 180, eventAgeMs: 200, pcmTimeoutMs: 250, sensitivity: 1, silenceDbfs: -65,
  colorDurationMs: 400, colorIntervalMs: 300, colorThreshold: 12, smoothingMs: 200
});
const channels = ['speed', 'brightness', 'color'];
const owners = ['speed', 'brightness', 'speed', 'brightness', 'color', 'speed'];
const rgbKeys = ['r', 'g', 'b'];
const equal = (a, b) => JSON.stringify(a) === JSON.stringify(b);
const tally = () => ({ formed: 0, sent: 0, confirmed: 0, displaced: 0, expired: 0, unknown: 0, cancelled: 0 });
const pulseEnd = mod => mod.attack_ms + mod.hold_ms + mod.release_ms;

function settings(previous, options) {
  const next = { ...previous, ...options };
  for (const key of Object.keys(options)) {
    if (!Object.prototype.hasOwnProperty.call(LOCAL_DEFAULTS, key)) throw RangeError(key);
  }
  for (const key of [...channels, 'overlap']) {
    if (typeof next[key] !== 'boolean') throw RangeError(key);
  }
  for (const key of ['minSpeed', 'maxSpeed', 'minBrightness', 'maxBrightness',
    'speedPeak', 'brightnessPeak', 'colorThreshold']) {
    if (!Number.isInteger(next[key]) || next[key] < 0 || next[key] > 255) throw RangeError(key);
  }
  for (const key of ['attackMs', 'releaseMs', 'colorDurationMs', 'holdMs', 'accentIntervalMs',
    'eventAgeMs', 'pcmTimeoutMs', 'colorIntervalMs', 'smoothingMs']) {
    const minimum = ['attackMs', 'releaseMs', 'colorDurationMs'].includes(key) ? 30 :
      ['eventAgeMs', 'pcmTimeoutMs'].includes(key) ? 1 : 0;
    if (!Number.isInteger(next[key]) || next[key] < minimum || next[key] > 60000) throw RangeError(key);
  }
  if (next.minSpeed > next.maxSpeed || next.minBrightness > next.maxBrightness ||
      next.attackMs + next.holdMs + next.releaseMs > 60000 ||
      !Number.isFinite(next.sensitivity) || next.sensitivity < 0 ||
      !Number.isFinite(next.silenceDbfs) || next.silenceDbfs > 0 ||
      (next.fixedSpeed !== null && (!Number.isInteger(next.fixedSpeed) ||
        next.fixedSpeed < next.minSpeed || next.fixedSpeed > next.maxSpeed))) throw RangeError('Configuration');
  return Object.freeze(next);
}

export class ModulationController {
  constructor(options = {}, hz = 10) {
    if (![10, 25, 50].includes(hz)) throw RangeError('HTTP frequency');
    this.sendInterval = 1000 / hz;
    this.config = settings(LOCAL_DEFAULTS, options);
    this.state = 'idle';
    this.serial = 0;
  }

  configure(options) {
    this.config = settings(this.config, options);
  }

  start(now, { color, occupied = [] }) {
    if (!Number.isFinite(now) || !color || rgbKeys.some(key =>
      !Number.isInteger(color[key]) || color[key] < 0 || color[key] > 255)) throw RangeError('Session seed');
    this.state = 'running';
    this.reason = null;
    this.clock = this.lastPcm = now;
    this.lastAnalysis = this.lastAccent = this.lastSend = this.lastColor = -Infinity;
    this.level = 0;
    this.motion = 0;
    this.intensity = 0;
    this.silent = true;
    this.initialColor = { ...color };
    this.goalColor = null;
    this.colorGoalAt = null;
    this.occupied = new Set(occupied);
    this.slots = Array.from({ length: 8 }, () => ({
      confirmed: null, transmitted: null, uncertain: [], desired: null, waitingSince: null
    }));
    this.events = { speed: null, brightness: null };
    this.stats = { speed: tally(), brightness: tally() };
    this.flight = null;
    this.pulseIndex = 0;
  }

  enabled(channel) {
    return this.config[channel] && !owners.some((owner, slot) =>
      owner === channel && (slot !== 5 || this.config.overlap) && this.occupied.has(slot));
  }

  advance(now, pcm = false) {
    if (!Number.isFinite(now) || now < this.clock) throw RangeError('Monotonic clock');
    if (this.state !== 'running') return false;
    if (now - this.lastPcm >= this.config.pcmTimeoutMs) {
      this.stop('pcm-timeout');
      return false;
    }
    const elapsed = now - this.clock;
    const c = this.config;
    const blend = c.smoothingMs ? -Math.expm1(-elapsed / c.smoothingMs) : 1;
    this.level += ((this.intensity ?? 0) - this.level) * blend;
    this.motion += ((this.silent === false ? (c.fixedSpeed === null ? this.intensity :
      (c.fixedSpeed - c.minSpeed) / Math.max(1, c.maxSpeed - c.minSpeed)) : 0) - this.motion) * blend;
    this.clock = now;
    if (pcm) this.lastPcm = now;
    for (const channel of Object.keys(this.events)) {
      const event = this.events[channel];
      if (!event) continue;
      if (event.expiresAtMs <= now) this.dropEvent(channel, 'expired');
      else if (!this.enabled(channel)) this.dropEvent(channel, 'cancelled');
    }
    return true;
  }

  pcm(now) {
    return this.advance(now, true);
  }

  discontinuity() {
    this.lastAnalysis = this.lastAccent = -Infinity;
    this.intensity = 0;
    this.silent = true;
    for (const channel of Object.keys(this.events)) this.dropEvent(channel, 'cancelled');
  }

  ingest(frame, now) {
    if (!this.advance(now) || frame.timeMs > now || frame.timeMs <= this.lastAnalysis ||
        !Number.isFinite(frame.timeMs) || !Number.isFinite(frame.intensity) ||
        frame.intensity < 0 || frame.intensity > 1 || typeof frame.silent !== 'boolean') return false;
    this.lastAnalysis = frame.timeMs;
    this.intensity = frame.silent ? 0 : frame.intensity;
    this.silent = frame.silent;
    const c = this.config;
    if (!frame.silent && Number.isFinite(frame.dominantHz) && frame.dominantHz > 0) {
      const goal = frequencyColor(frame.dominantHz);
      if (!this.goalColor || rgbKeys.some(key => Math.abs(goal[key] - this.goalColor[key]) >= c.colorThreshold) &&
          !equal(goal, this.goalColor)) {
        this.goalColor = goal;
        this.colorGoalAt ??= now;
      }
    }
    if (!frame.silent && Number.isFinite(frame.accentStrength) && frame.accentStrength > 0 &&
        frame.timeMs - this.lastAccent >= c.accentIntervalMs) {
      this.lastAccent = frame.timeMs;
      for (const channel of Object.keys(this.events)) {
        if (!this.enabled(channel)) continue;
        const event = { id: ++this.serial, timeMs: frame.timeMs,
          expiresAtMs: frame.timeMs + c.eventAgeMs, strength: Math.min(1, frame.accentStrength) };
        this.stats[channel].formed++;
        if (event.expiresAtMs <= now) {
          this.stats[channel].expired++;
          continue;
        }
        this.dropEvent(channel, 'displaced');
        this.events[channel] = event;
      }
    }
    return true;
  }

  dropEvent(channel, reason) {
    if (!this.events[channel]) return;
    this.events[channel] = null;
    this.stats[channel][reason]++;
  }

  stop(reason = 'stopped') {
    if (this.state !== 'running') return;
    for (const channel of Object.keys(this.events)) this.dropEvent(channel, 'cancelled');
    this.state = 'close';
    this.reason = reason;
  }

  possibilities(slot) {
    const { confirmed, uncertain } = this.slots[slot];
    return [confirmed, ...uncertain];
  }

  reserve(slot, now) {
    return Math.max(0, ...this.possibilities(slot).filter(record => record?.mod.type === 'pulse' &&
      now < record.latest + 30 + pulseEnd(record.mod)).map(record => record.mod.peak));
  }

  baseCeiling(slot) {
    return Math.max(0, ...this.possibilities(slot).map(record => record?.mod.value ?? 0));
  }

  active(slot) {
    return !this.occupied.has(slot) && this.enabled(owners[slot]) &&
      (slot !== 5 || this.config.overlap);
  }

  absolute(now) {
    const c = this.config;
    return {
      speed: Math.round(c.minSpeed + this.motion * (c.maxSpeed - c.minSpeed)),
      brightness: Math.max(0, Math.min(
        Math.round(c.minBrightness + this.level * (c.maxBrightness - c.minBrightness)),
        c.maxBrightness - this.reserve(3, now)
      )),
      color: this.goalColor ?? this.initialColor
    };
  }

  colorFrom(now) {
    const records = this.possibilities(4);
    if (this.slots[4].uncertain.length && records.some(record => record?.mod.type === 'ramp' &&
        now < record.latest + 30 + record.mod.duration_ms)) return null;
    const colors = records.flatMap(record => {
      if (!record || record.mod.op === 'remove') return [this.initialColor];
      const { from, to, duration_ms: duration } = record.mod;
      return [record.sent, record.latest + 30].map(start => {
        const weight = Math.trunc(4096 * Math.max(0, Math.min(duration, now - start)) / duration);
        return Object.fromEntries(rgbKeys.map(key =>
          [key, Math.round(from[key] + (to[key] - from[key]) * weight / 4096)]));
      });
    });
    return Object.fromEntries(rgbKeys.map(key => {
      const values = colors.map(color => color[key]);
      return [key, Math.round((Math.min(...values) + Math.max(...values)) / 2)];
    }));
  }

  candidates(now) {
    const removals = [];
    const durable = [];
    const c = this.config;
    const absolute = this.absolute(now);
    for (let slot = 0; slot < owners.length; slot++) {
      const record = this.slots[slot];
      const channel = owners[slot];
      const possible = this.possibilities(slot);
      const hasGenerator = possible.some(item => item?.mod.op === 'upsert');
      if (!this.active(slot)) {
        record.waitingSince = null;
        record.desired = hasGenerator ? { op: 'remove', slot } : null;
        if (hasGenerator) removals.push({ mod: record.desired });
        continue;
      }
      let mod;
      if (slot < 2) {
        const value = absolute[channel];
        mod = { op: 'upsert', slot, target: channel, type: 'set', mix: 'replace', value };
        record.desired = mod;
      } else if (slot === 4 && this.goalColor) {
        record.desired = { target: 'color', to: this.goalColor, duration_ms: c.colorDurationMs };
        const targetMatches = !record.uncertain.length && equal(record.confirmed?.mod.to, this.goalColor);
        if (!targetMatches) record.waitingSince ??= this.colorGoalAt ?? now;
        if (!targetMatches && now - this.lastColor >= c.colorIntervalMs) {
          const from = this.colorFrom(now);
          if (from) mod = { op: 'upsert', slot, target: channel, type: 'ramp', mix: 'replace',
            from, to: this.goalColor, duration_ms: c.colorDurationMs };
        }
        if (!targetMatches && !mod) continue;
      } else {
        record.desired = null;
      }
      if (!mod || (!record.uncertain.length && equal(mod, record.confirmed?.mod))) {
        record.waitingSince = null;
        continue;
      }
      record.waitingSince ??= now;
      durable.push({ mod, deadline: record.waitingSince + 300 });
    }
    // Remove additive contributions before exposing the permanent base.
    removals.sort((a, b) => Number(a.mod.slot < 2) - Number(b.mod.slot < 2));
    durable.sort((a, b) => a.deadline - b.deadline || a.mod.slot - b.mod.slot);
    return { removals, durable };
  }

  impulse(now) {
    const c = this.config;
    const candidates = Object.entries(this.events).filter(([channel, event]) => {
      const base = this.slots[channel === 'speed' ? 0 : 1];
      return event && this.enabled(channel) && base.confirmed?.mod.type === 'set' &&
        !base.uncertain.some(record => record.mod.op === 'remove');
    }).sort((a, b) => a[1].expiresAtMs - b[1].expiresAtMs);
    for (const [channel, event] of candidates) {
      const speed = channel === 'speed';
      const slot = speed ? (c.overlap && this.pulseIndex % 2 ? 5 : 2) : 3;
      const available = speed ? 255 - this.baseCeiling(0) -
        (c.overlap ? this.reserve(slot === 2 ? 5 : 2, now) : 0) :
        c.maxBrightness - this.baseCeiling(1);
      const mod = pulseDescriptor(c, channel, slot, event, available);
      if (mod) return { channel, event, mod };
    }
    return null;
  }

  next(now, { keepalive = false } = {}) {
    if (!this.advance(now)) return this.state === 'close' ? { close: this.reason } : null;
    const { removals, durable } = this.candidates(now);
    if (this.flight || now - this.lastSend < this.sendInterval) return null;
    const fence = this.slots.some(slot => slot.uncertain.some(record => record.latest === Infinity));
    const item = removals[0] ?? (durable[0]?.deadline <= now ? durable[0] : null) ??
      (fence ? null : this.impulse(now) ?? durable[0]);
    if (!item && !fence && !keepalive) return null;
    return { id: ++this.serial, body: item ? { mod: structuredMod(item.mod) } : { keepalive: true },
      event: item?.event ? { ...item.event, channel: item.channel } : null };
  }

  sent(packet, now) {
    if (this.flight || !this.advance(now) || now - this.lastSend < this.sendInterval) return false;
    const { event, body } = packet;
    if (event && (event.expiresAtMs <= now || this.events[event.channel]?.id !== event.id)) return false;
    const mod = body.mod;
    if (event) {
      // Revalidate at dispatch, including a changed brightness ceiling.
      const current = this.impulse(now);
      if (current?.event.id !== event.id || !equal(current.mod, mod)) return false;
      this.events[event.channel] = null;
      this.stats[event.channel].sent++;
      if (event.channel === 'speed') this.pulseIndex++;
    } else if (mod) {
      const { removals, durable } = this.candidates(now);
      if (![...removals, ...durable].some(item => equal(item.mod, mod))) return false;
    }
    this.lastSend = now;
    this.flight = { id: packet.id, event, mod: mod ? structuredMod(mod) : null, sent: now, latest: Infinity };
    if (mod) {
      this.slots[mod.slot].transmitted = this.flight;
      if (mod.slot === 4) this.lastColor = now;
    }
    return true;
  }

  settle(id, outcome, now) {
    if (!['accepted', 'rejected', 'unknown', 'session-lost'].includes(outcome))
      throw RangeError('Dispatch outcome');
    const record = this.flight;
    if (!record || record.id !== id) return false;
    this.advance(now);
    this.flight = null;
    if (outcome === 'session-lost') this.stop('session-lost');
    if (outcome === 'accepted') {
      // A newer accepted sequence bounds when any still-possible older request was accepted.
      for (const slot of this.slots) {
        for (const prior of slot.uncertain) prior.latest = Math.min(prior.latest, now);
      }
    }
    if (record.event && outcome === 'accepted') this.stats[record.event.channel].confirmed++;
    if (record.event && outcome === 'unknown') this.stats[record.event.channel].unknown++;
    if (!record.mod) return true;
    const slot = this.slots[record.mod.slot];
    if (outcome === 'accepted') {
      record.latest = now;
      slot.confirmed = record;
      slot.uncertain = [];
      if (equal(slot.desired, record.mod) || record.mod.slot === 4 &&
          equal(slot.desired?.to, record.mod.to)) slot.waitingSince = null;
      if (record.mod.slot === 4 && equal(record.mod.to, this.goalColor)) this.colorGoalAt = null;
    } else if (outcome === 'unknown') {
      slot.uncertain.push(record);
      if (slot.uncertain.length >= 8) this.stop('unresolved-delivery');
    }
    return true;
  }

  snapshot() {
    return JSON.parse(JSON.stringify({
      state: this.state, reason: this.reason, stats: this.stats,
      absolute: this.slots ? this.absolute(this.clock) : null,
      conflicts: this.slots ? channels.filter(channel => this.config[channel] && !this.enabled(channel)) : [],
      brightnessLimitPending: Boolean(this.slots && this.enabled('brightness') &&
        this.baseCeiling(1) + this.reserve(3, this.clock) > this.config.maxBrightness),
      slots: this.slots
    }));
  }
}

function structuredMod(mod) {
  return JSON.parse(JSON.stringify(mod));
}

export function pulseDescriptor(config, channel, slot, event, available) {
  const limit = channel === 'speed' ? config.speedPeak : config.brightnessPeak;
  const peak = Math.min(available, Math.round(event.strength * limit));
  if (peak <= 0) return null;
  return { op: 'upsert', slot, target: channel, mix: 'add',
    type: 'pulse', from: 0, peak, attack_ms: config.attackMs, hold_ms: config.holdMs,
    release_ms: config.releaseMs, restart: true };
}
