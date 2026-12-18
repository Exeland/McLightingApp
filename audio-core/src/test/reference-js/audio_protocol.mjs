export const HEADER = 40;
export const SAMPLES = 960;
export const RATE = 48000;
export const FRAME = HEADER + SAMPLES * 2;
export const SOURCES = ['test', 'microphone', 'playback'];
export const STATES = ['running', 'suspended', 'ended'];

export function decode(buffer) {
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


