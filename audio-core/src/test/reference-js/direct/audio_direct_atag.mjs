export function encodeAtagV2(token, sequence, { speed, brightness, color }, mask = 7) {
  if (!(token instanceof Uint8Array) || token.length !== 16)
    throw new RangeError('ATAG token must contain 16 bytes');
  if (!Number.isInteger(sequence) || sequence < 1 || sequence > 0xffffffff)
    throw new RangeError('ATAG sequence');
  if (!Number.isInteger(mask) || mask < 0 || mask > 7)
    throw new RangeError('ATAG mask');
  const tags = [];
  if (mask & 1) tags.push(1, 1, speed);
  if (mask & 2) tags.push(2, 1, brightness);
  if (mask & 4) tags.push(3, 3, color?.r, color?.g, color?.b);
  if (tags.some(value => !Number.isInteger(value) || value < 0 || value > 255))
    throw new RangeError('ATAG channel value');

  const packet = new Uint8Array(24 + tags.length);
  packet.set([0x4d, 0x4c, 2, 0]);
  new DataView(packet.buffer).setUint32(4, sequence, true);
  packet.set(token, 8);
  packet.set(tags, 24);
  return packet;
}
