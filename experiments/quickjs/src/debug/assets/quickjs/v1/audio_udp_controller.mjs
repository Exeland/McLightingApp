import { LOCAL_DEFAULTS, ModulationController, pulseDescriptor } from './audio_local_controller.mjs';

export class UdpModulationController {
  constructor(options = {}, hz = 25) {
    if (![10, 25, 50].includes(hz)) throw RangeError('UDP frequency');
    const fixedSpeed = options.fixedSpeed ?? Math.min(options.maxSpeed ?? LOCAL_DEFAULTS.maxSpeed,
      Math.max(options.minSpeed ?? LOCAL_DEFAULTS.minSpeed, 120));
    this.core = new ModulationController({ ...options, fixedSpeed,
      brightness: false, color: false, overlap: false });
    this.interval = 1000 / hz;
  }

  get config() { return this.core.config; }

  // Call only after HTTP sequence 1 has returned 200.
  start(now, receipt) {
    const { version, token, session, port, transport } = receipt;
    if (version !== 1 || typeof token !== 'string' || !/^[0-9a-f]{32}$/.test(token) ||
        !Number.isInteger(session) || session < 1 || session > 2147483647 ||
        !Number.isInteger(port) || port < 1 || port > 65535 || transport !== 'udp') {
      throw RangeError('UDP session receipt');
    }
    this.core.start(now, { color: { r: 0, g: 0, b: 0 } });
    this.identity = { version, token, session };
    this.port = port;
    this.sequence = 1;
    this.lastSend = -Infinity;
    this.confirmedBase = this.config.fixedSpeed;
    this.handedOff = this.sent = this.sendFailed = 0;
  }

  pcm(now) { return this.core.pcm(now); }
  ingest(frame, now) { return this.core.ingest(frame, now); }
  discontinuity() { this.core.discontinuity(); }
  stop(reason) {
    this.core.stop(reason);
    this.confirmedBase = null;
  }

  // send must synchronously attempt local socket submission and return true on success.
  tick(now, send) {
    if (this.core.state === 'idle') return null;
    if (!this.core.advance(now)) {
      this.confirmedBase = null;
      return { close: this.core.reason };
    }
    if (now - this.lastSend < this.interval) return null;
    if (this.sequence === 2147483647) {
      this.stop('sequence-exhausted');
      return { close: this.core.reason };
    }
    const event = this.core.events.speed;
    const mod = event && pulseDescriptor(this.config, 'speed', 0, event, 255 - this.confirmedBase);
    const body = { ...this.identity, sequence: ++this.sequence,
      ...(mod ? { mod } : { keepalive: true }) };
    this.lastSend = now;
    if (mod) {
      this.core.events.speed = null;
      this.handedOff++;
    }
    let sent = false;
    try {
      sent = send(JSON.stringify(body), this.port, mod ? { ...event, channel: 'speed' } : null) === true;
    } catch {
      // A local failure consumes the sequence and the event.
    }
    if (mod) {
      if (sent) this.sent++;
      else this.sendFailed++;
    }
    return { sequence: body.sequence, sent };
  }

  snapshot() {
    const { state, reason, stats } = this.core;
    const { formed = 0, expired = 0, displaced = 0, cancelled = 0 } = stats?.speed ?? {};
    return { state, reason, confirmedBase: state === 'running' ? this.confirmedBase : null,
      stats: { speed: { formed, handedOff: this.handedOff ?? 0, sent: this.sent ?? 0,
        dropped: expired + displaced + cancelled + (this.sendFailed ?? 0),
        expired, displaced, cancelled, sendFailed: this.sendFailed ?? 0 } } };
  }
}

// post(body) resolves to { status, body } with parsed JSON for session opening.
export async function openUdpModulation(controller, post, now) {
  const opening = await post({ realtime: true, transport: 'udp' });
  if (opening.status !== 200) throw Error('UDP session open: HTTP ' + opening.status);
  const receipt = opening.body;
  const session = receipt?.session;
  try {
    const baseline = await post({ realtime: true, session, sequence: 1,
      speed: controller.config.fixedSpeed });
    if (baseline.status !== 200) throw Error('UDP base: HTTP ' + baseline.status);
    controller.start(now(), receipt);
  } catch (error) {
    if (Number.isInteger(session) && session > 0) {
      try { await post({ realtime: false, session }); } catch { /* watchdog */ }
    }
    throw error;
  }
}
