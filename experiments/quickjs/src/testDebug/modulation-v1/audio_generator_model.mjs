const UNIT = 4096;
const fields = ['r', 'g', 'b'];
const duration = mod => mod.attack_ms + mod.hold_ms + mod.release_ms;

function weight(mod, elapsed) {
  switch (mod.type) {
  case 'set': return UNIT;
  case 'ramp': return Math.trunc(Math.min(elapsed, mod.duration_ms) * UNIT / mod.duration_ms);
  case 'pulse': {
    const end = duration(mod);
    if (elapsed >= end) return null;
    if (elapsed < mod.attack_ms) return Math.trunc(elapsed * UNIT / mod.attack_ms);
    if (elapsed < mod.attack_ms + mod.hold_ms) return UNIT;
    return Math.trunc((end - elapsed) * UNIT / mod.release_ms);
  }
  default: throw RangeError('Unsupported lab generator');
  }
}

export class GeneratorModel {
  constructor(base) {
    this.base = base;
    this.slots = Array(8).fill(null);
  }

  update(mod, now) {
    if (mod.op === 'remove') {
      this.slots[mod.slot] = null;
      return;
    }
    const { restart, ...spec } = mod;
    const previous = this.slots[mod.slot];
    if (!restart && previous && JSON.stringify(previous.spec) === JSON.stringify(spec)) return;
    this.slots[mod.slot] = { spec, started: now };
  }

  sample(now) {
    const names = ['speed', 'brightness', ...fields];
    const base = Object.fromEntries(names.map(name =>
      [name, UNIT * (this.base[name] ?? this.base.color[name])]));
    const add = Object.fromEntries(names.map(name => [name, 0]));
    for (const slot of this.slots) {
      if (!slot) continue;
      const { spec, started } = slot;
      const blend = weight(spec, Math.max(0, now - started));
      if (blend === null) continue;
      const from = spec.from ?? spec.value;
      const to = spec.to ?? spec.peak ?? spec.value;
      for (const key of spec.target === 'color' ? fields : [spec.target]) {
        const a = spec.target === 'color' ? from[key] : from;
        const b = spec.target === 'color' ? to[key] : to;
        const value = a * UNIT + (b - a) * blend;
        if (spec.mix === 'add') add[key] += value;
        else base[key] = value;
      }
    }
    const [speed, brightness, r, g, b] = names.map(name =>
      Math.min(255, Math.max(0, Math.trunc((base[name] + add[name] + UNIT / 2) / UNIT))));
    return { speed, brightness, color: { r, g, b } };
  }
}

export class SimulatedTransport {
  constructor(controller, model, log = () => {}) {
    this.controller = controller;
    this.model = model;
    this.log = log;
    this.pending = null;
    this.waitingMods = [];
    this.sequence = 0;
    this.lastAccepted = 0;
    this.localTick = 0;
    this.closed = false;
  }

  tick(now, { delayMs = 0, dropCommandEvery = 0, dropResponseEvery = 0 } = {}) {
    if (this.closed) return;
    const pending = this.pending;
    if (pending && pending.receiveAt <= now && !pending.delivered) {
      pending.delivered = true;
      pending.expired = pending.receiveAt - this.lastAccepted >= 500;
      if (!pending.dropCommand && !pending.expired) {
        this.lastAccepted = pending.receiveAt;
        if (pending.packet.body.mod) {
          this.waitingMods.push({ time: Math.ceil(pending.receiveAt / 30) * 30, mod: pending.packet.body.mod });
        }
      }
      const delivery = pending.dropCommand ? 'command-lost' : pending.expired ? 'session-expired' :
        pending.packet.body.mod ? 'applied-next-tick' : 'keepalive-received';
      this.log(delivery, pending.packet, pending.receiveAt);
    }
    while (this.waitingMods.length && this.waitingMods[0].time <= now) {
      const { time, mod } = this.waitingMods.shift();
      this.model.update(mod, time);
    }
    this.localTick = Math.floor(now / 30) * 30;
    if (pending && pending.replyAt <= now) {
      const outcome = pending.dropResponse || pending.dropCommand ? 'unknown' :
        pending.expired ? 'session-lost' : 'accepted';
      this.controller.settle(pending.packet.id, outcome, now);
      this.log(outcome, pending.packet, now);
      this.pending = null;
    }
    if (now - this.lastAccepted >= 500) this.controller.stop('session-lost');
    const packet = this.controller.next(now, { keepalive: true });
    if (packet?.close) {
      this.closed = true;
      this.pending = null;
      this.waitingMods = [];
      this.model.slots.fill(null);
      this.log('close', packet, now);
    } else if (packet && this.controller.sent(packet, now)) {
      this.sequence++;
      const dropResponse = Boolean(dropResponseEvery && this.sequence % dropResponseEvery === 0);
      const dropCommand = Boolean(dropCommandEvery && this.sequence % dropCommandEvery === 0);
      this.pending = { packet, receiveAt: now + delayMs, delivered: false, dropResponse, dropCommand,
        replyAt: now + 2 * delayMs + (dropResponse || dropCommand ? 100 : 0) };
      this.log('sent', packet, now);
    }
  }

  sample() {
    return this.model.sample(this.localTick);
  }
}
