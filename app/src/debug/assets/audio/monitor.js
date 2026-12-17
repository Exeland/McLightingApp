'use strict';
{
const HEADER = 40;
const SAMPLES = 960;
const RATE = 48000;
const FRAME = HEADER + SAMPLES * 2;
const SOURCES = ['test', 'microphone', 'playback'];
const STATES = ['running', 'suspended', 'ended'];

function decode(buffer) {
  if (!(buffer instanceof ArrayBuffer) || buffer.byteLength !== FRAME) throw Error('Invalid frame size');
  const view = new DataView(buffer);
  if (view.getUint32(0) !== 0x4d434155) throw Error('Invalid magic');
  const metadata = decodeMcau(view);
  const samples = new Float32Array(SAMPLES);
  for (let i = 0; i < SAMPLES; i++) samples[i] = view.getInt16(HEADER + i * 2, true) / 32768;
  return { ...metadata, samples };
}

function decodeMcau(view) {

  if (view.getUint8(4) !== 1) throw Error('Unsupported protocol version');
  const source = SOURCES[view.getUint8(5)];
  const state = STATES[view.getUint8(6)];
  const flags = view.getUint8(7);
  const sequence = view.getUint32(24, true);
  const position = view.getBigUint64(28, true);
  if (!source || !state || flags > 1 || view.getUint16(36, true) !== RATE ||
      view.getUint8(38) !== 1 || view.getUint8(39) !== 1 ||
      position !== BigInt(sequence) * BigInt(SAMPLES)) throw Error('Invalid stream metadata');
  const session = Array.from(new Uint8Array(view.buffer, 8, 16), byte => byte.toString(16).padStart(2, '0')).join('');
  return { source, state, sequence, position, session, discontinuity: Boolean(flags) };
}



function websocketTransport(url, handlers) {
  const socket = new WebSocket(url);
  socket.binaryType = 'arraybuffer';
  socket.onopen = handlers.open;
  socket.onmessage = event => handlers.frame(event.data);
  socket.onerror = () => handlers.error('WebSocket error');
  socket.onclose = handlers.close;
  return () => {
    socket.onopen = socket.onmessage = socket.onerror = socket.onclose = null;
    socket.close();
  };
}





class AudioReceiver {
  constructor({ transport = websocketTransport, capacity = 8 } = {}) {
    if (!Number.isSafeInteger(capacity) || capacity < 1) throw RangeError('Invalid capacity');
    this.transport = transport;
    this.capacity = capacity;
    this.reset();
  }

  reset() {
    this.queue = [];
    this.latest = null;
    this.http = null;
    this.lastArrival = null;
    this.frameInterval = null;
    this.revision = (this.revision ?? 0) + 1;
    this.stats = { received: 0, missing: 0, dropped: 0, bytes: 0, rejected: 0, requests: 0, sessions: 0 };
    this.error = '';
    this.status = 'disconnected';
  }

  connect(url, transport = this.transport) {
    this.stop();
    this.reset();
    this.status = 'connecting';
    const generation = this.generation;
    const active = callback => value => {
      if (this.generation === generation) callback(value);
    };
    try {
      this.release = transport(url, {
        open: active(() => { this.status = 'connected'; }),
        close: active(() => { this.stop(); }),
        error: active(message => {
          this.error = message;
          if (transport !== websocketTransport) this.clearAudio();
        }),
        request: active(() => { this.stats.requests++; }),
        batch: active(batch => { this.acceptBatch(batch); globalThis.AudioExperiment?.batch(this); }),
        frame: active(buffer => this.accept(buffer))
      });
    } catch (error) {
      this.error = error.message;
      this.stop();
    }
  }

  stop() {
    this.generation = (this.generation ?? 0) + 1;
    this.release?.();
    this.release = null;
    this.status = 'disconnected';
    this.queue.length = 0;
  }

  clearAudio() {
    this.stats.dropped += this.queue.length;
    this.queue.length = 0;
    this.revision++;
    this.lastArrival = this.frameInterval = null;
  }

  acceptBatch(batch) {
    this.stats.bytes += batch.length;
    const previous = this.http;
    if ((previous && batch.revision <= previous.revision) || (!batch.session && previous?.session) ||
        (previous?.session === batch.session &&
         (batch.delivered < previous.delivered || batch.dropped < previous.dropped ||
          batch.source !== previous.source ||
          (batch.blocks.length && this.latest && batch.blocks[0].sequence <= this.latest.sequence)))) {
      this.reject('Stale HTTP audio batch');
      return;
    }
    if (batch.session !== previous?.session) {
      if (batch.session) this.stats.sessions++;
      this.stats.missing = 0;
      this.clearAudio();
      this.latest = null;
    }
    if (batch.state !== 'RUNNING') this.clearAudio();
    this.http = { ...batch, count: batch.blocks.length };
    delete this.http.blocks;
    this.error = '';
    for (const block of batch.blocks) this.acceptBlock(block);
    if (batch.blocks.length) this.recordArrival();
  }

  recordArrival() {
    const now = performance.now();
    this.frameInterval = this.lastArrival === null ? null : now - this.lastArrival;
    this.lastArrival = now;
  }

  reject(message) {
    this.stats.rejected++;
    this.error = message;
  }

  accept(buffer) {
    this.stats.bytes += buffer?.byteLength ?? 0;
    try {
      this.acceptBlock(decode(buffer));
      this.recordArrival();
    } catch (error) {
      this.reject(error.message);
    }
  }

  acceptBlock(block) {
    const previous = this.latest;
    if (previous?.session === block.session) {
      if (previous.source !== block.source || previous.state === 'ended' ||
          block.sequence <= previous.sequence) throw Error('Invalid stream sequence');
      const gap = block.sequence - previous.sequence - 1;
      this.stats.missing += gap;
      if (gap || block.discontinuity || block.state !== 'running') this.clearAudio();
    } else {
      this.clearAudio();
      if (!this.http) {
        this.stats.sessions++;
        this.stats.missing = 0;
      }
      this.stats.missing += block.sequence;
    }
    this.latest = block;
    this.stats.received++;
    if (block.state !== 'running') return;
    if (this.queue.length === this.capacity) {
      this.queue.shift();
      this.stats.dropped++;
      this.revision++;
    }
    this.queue.push(block);
  }

  drain(consume) {
    for (const block of this.queue.splice(0)) consume(block);
  }

  get bufferedSamples() {
    return this.queue.length * SAMPLES;
  }
}





const APPASSETS_ENDPOINT = '/audio/v1/frames';
const HTTP_STATES = ['STOPPED', 'STARTING', 'RUNNING', 'STOPPING', 'ERROR'];
const MAX_FRAMES = 4;

async function readBatch(response) {
  if (response.status !== 200) {
    await response.body?.cancel();
    throw Error('Audio HTTP ' + response.status);
  }
  const header = name => response.headers.get('X-Audio-' + name);
  const decimal = name => {
    const raw = header(name);
    const value = Number(raw);
    if (!/^\d+$/.test(raw ?? '') || !Number.isSafeInteger(value)) throw Error('Invalid X-Audio-' + name);
    return value;
  };
  if (header('Version') !== '1') throw Error('Unsupported HTTP audio version');
  const state = header('State');
  const session = header('Session');
  const sourceId = header('Source');
  const source = /^[0-2]$/.test(sourceId ?? '') ? SOURCES[Number(sourceId)] : null;
  const revision = decimal('Revision');
  const captureLoss = header('Capture-Loss');
  if (revision < 1 || !HTTP_STATES.includes(state) ||
      !(session && /^[0-9a-f]{32}$/.test(session) && source ||
        session === '' && sourceId === 'none' && state === 'STOPPED') ||
      captureLoss !== (source && source !== 'test' ? 'unknown' : 'none')) {
    throw Error('Invalid HTTP audio metadata');
  }
  const dropped = decimal('Dropped'), delivered = decimal('Delivered');
  const detail = header('Detail') ?? '';
  const contentType = response.headers.get('Content-Type')?.split(';')[0].trim();
  if (contentType !== 'application/octet-stream') throw Error('Invalid HTTP audio content type');

  const reader = response.body?.getReader();
  const bytes = new Uint8Array(MAX_FRAMES * FRAME);
  let length = 0;
  if (reader) {
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        if (length + value.length > bytes.length) throw Error('Invalid HTTP audio response size');
        bytes.set(value, length);
        length += value.length;
      }
    } catch (error) {
      await reader.cancel().catch(() => {});
      throw error;
    } finally {
      reader.releaseLock();
    }
  }
  if (length % FRAME || (length && state !== 'RUNNING')) throw Error('Invalid HTTP audio response size');
  const blocks = [];
  for (let offset = 0; offset < length; offset += FRAME) {
    const block = decode(bytes.buffer.slice(offset, offset + FRAME));
    if (block.session !== session || block.source !== source || block.state !== 'running' ||
        (blocks.length && blocks.at(-1).sequence >= block.sequence)) throw Error('Mixed or out-of-order HTTP audio batch');
    blocks.push(block);
  }
  return { state, session, source, revision, captureLoss, dropped, delivered, detail, blocks, length };
}

function appassetsTransport({ token, fetcher = globalThis.fetch, timeout = 1500 }, handlers) {
  if (!token) throw Error('Missing appassets audio token');
  let active = true;
  let controller, delay;
  async function poll() {
    const started = performance.now();
    controller = new AbortController();
    const deadline = setTimeout(() => controller.abort(), timeout);
    handlers.request();
    let interval = 100;
    try {
      const response = await fetcher(APPASSETS_ENDPOINT, {
        headers: { 'X-Audio-Token': token }, cache: 'no-store', redirect: 'error', signal: controller.signal
      });
      if (!active || controller.signal.aborted) {
        await response.body?.cancel();
        return;
      }
      const batch = await readBatch(response);
      if (active && !controller.signal.aborted) {
        handlers.open();
        handlers.batch({ ...batch, duration: performance.now() - started });
        interval = batch.blocks.length ? 20 : batch.state === 'RUNNING' ? 40 : 100;
      }
    } catch (error) {
      if (active && !controller.signal.aborted) handlers.error(error.message);
    } finally {
      const expired = controller.signal.aborted;
      clearTimeout(deadline);
      controller.abort();
      if (active) {
        if (expired) handlers.error('HTTP audio request timed out');
        delay = setTimeout(poll, interval);
      }
    }
  }
  void poll();
  return () => {
    active = false;
    clearTimeout(delay);
    controller.abort();
  };
}



const { AudioAnalyzer } = globalThis.AudioDsp;

const receiver = new AudioReceiver();
const analyzer = new AudioAnalyzer();
const element = id => document.getElementById(id);
let attempt = 0;
let revision = receiver.revision;
globalThis.AudioProbeTransport = {
  disconnect() { receiver.stop(); },
  connect(port) {
    const transport = (_, handlers) => {
      let active = true;
      port.onmessage = async ({data}) => {
        if (!active) return;
        try {
          const message = JSON.parse(data);
          const bytes = Uint8Array.from(atob(message.body), c => c.charCodeAt(0));
          const headers = {...message.headers, 'Content-Type': 'application/octet-stream'};
          const started = performance.now();
          const batch = await readBatch(new Response(bytes, {headers}));
          if (active) {
            handlers.open();
            handlers.batch({...batch, duration: performance.now() - started});
          }
        } catch (error) {
          if (active) handlers.error(error.message);
        } finally {
          if (active) port.postMessage('next');
        }
      };
      port.postMessage('next');
      return () => { active = false; port.close(); };
    };
    receiver.connect(null, transport);
  },
  restore() { if (appassetsToken) receiver.connect({token: appassetsToken}, appassetsTransport); }
};

let appassetsToken = '';
window.startAudioMonitor = token => {
  appassetsToken = token;
  globalThis.AudioExperiment?.setToken(token);
  element('transport').value = 'android';
  document.querySelector('form').requestSubmit();
};
let bytes = 0, speed = 0, lastTime = performance.now();

document.querySelector('form').onsubmit = async event => {
  event.preventDefault();
  const current = ++attempt;
  receiver.stop();
  receiver.reset();
  analyzer.reset();
  bytes = speed = 0;
  lastTime = performance.now();
  try {
    if (element('transport').value === 'android') {
      receiver.connect({ token: appassetsToken }, appassetsTransport);
      return;
    }
    let url = element('address').value.trim();
    if (!url) {
      const response = await fetch('/config');
      if (!response.ok) throw Error('Конфигурация имитатора недоступна');
      const { token } = await response.json();
      const query = new URLSearchParams({ token, tones: element('tones').value, fault: element('fault').value });
      url = 'ws://' + location.host + '/pcm?' + query;
    }
    if (current === attempt) receiver.connect(url);
  } catch (error) {
    if (current === attempt) receiver.error = error.message;
  }
};

element('stop').onclick = () => {
  attempt++;
  receiver.stop();
  analyzer.reset();
};
window.addEventListener('pagehide', element('stop').onclick);

function draw(id, values, min, max) {
  const canvas = element(id);
  const ctx = canvas.getContext('2d');
  ctx.clearRect(0, 0, canvas.width, canvas.height);
  if (!values) return;
  ctx.beginPath();
  ctx.strokeStyle = '#175e87';
  for (let i = 0; i < values.length; i++) {
    const x = i * (canvas.width - 1) / (values.length - 1);
    const y = (max - Math.max(min, Math.min(max, values[i]))) / (max - min) * (canvas.height - 1);
    if (i === 0) ctx.moveTo(x, y);
    else ctx.lineTo(x, y);
  }
  ctx.stroke();
}

const db = value => value == null ? '—' : value === -Infinity ? '−∞' : value.toFixed(2);
function update(now) {
  const fill = receiver.bufferedSamples;
  if (receiver.status === 'disconnected' || receiver.revision !== revision) analyzer.reset();
  revision = receiver.revision;
  if (!globalThis.AudioExperiment?.active) receiver.drain(block => analyzer.accept(block));
  const { latest, stats, status } = receiver;
  const { http } = receiver;
  const fresh = receiver.lastArrival !== null && now - receiver.lastArrival < 250;
  if (!fresh && receiver.lastArrival !== null) analyzer.reset();
  const result = fresh ? (globalThis.AudioExperiment?.active ? globalThis.AudioExperiment.result : analyzer.result) : null;
  if (now - lastTime >= 1000) {
    speed = Math.round((stats.bytes - bytes) * 1000 / (now - lastTime));
    bytes = stats.bytes;
    lastTime = now;
  }
  element('stats').textContent = [
    'Соединение · ' + status,
    latest ? 'v1 · PCM s16le · ' + RATE + ' Гц · mono · 20 мс · ' + latest.source + ' · ' + (http?.state ?? latest.state) : '',
    'Сеанс · ' + ((http?.session ?? latest?.session) || '—') + ' · сеансов ' + stats.sessions,
    http ? 'Android · ' + http.state + ' · ' + (http.source ?? '—') + ' · потери захвата ' + http.captureLoss + ' · ' + http.detail : '',
    http ? 'HTTP · запросов ' + stats.requests + ' · кадров в последнем ответе ' + http.count +
      ' · ' + http.duration.toFixed(1) + ' мс · отброшено Android ' + http.dropped +
      ' · выдано Android ' + http.delivered : 'HTTP · запросов ' + stats.requests,
    'Интервал поступления · ' + (receiver.frameInterval?.toFixed(1) ?? '—') + ' мс',
    http?.state === 'RUNNING' && http.count === 0 ? 'Последний ответ без новых кадров' : '',
    http?.state === 'RUNNING' && !fresh ? 'Ожидание PCM' : '',
    'Блоки · ' + stats.received + ' получено / ' + stats.missing + ' пропущено / ' +
      stats.rejected + ' отклонено / ' + stats.dropped + ' удалено из очереди',
    'Скорость · ' + speed + ' байт/с с заголовками',
    'Буфер · ' + fill + ' / ' + receiver.capacity * SAMPLES + ' отсчётов',
    'RMS · ' + db(result?.rmsDbfs) + ' dBFS   Peak · ' + db(result?.peakDbfs) + ' dBFS',
    'Доминирующая частота · ' + (result?.dominantHz?.toFixed(2) ?? '—') + ' Гц'
  ].filter(Boolean).join('\n');
  element('error').textContent = receiver.error;
  draw('wave', result?.signal, -1, 1);
  draw('spectrum', result?.spectrum, -100, 0);
  requestAnimationFrame(update);
}
requestAnimationFrame(update);




}
