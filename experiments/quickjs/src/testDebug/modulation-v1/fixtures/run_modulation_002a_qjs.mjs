import * as std from 'std';
import { checkModulation002A } from './check_modulation_002a.mjs';

const dir = scriptArgs[1] ?? 'tests/audio/fixtures';
const count = checkModulation002A(file => {
  const buffer = std.loadFile(dir + '/' + file, { binary: true });
  if (!buffer) throw Error('Cannot read ' + file);
  const view = new DataView(buffer);
  return Int16Array.from({ length: view.byteLength / 2 }, (_, i) => view.getInt16(i * 2, true));
});
print('PASS: ' + count + ' MODULATION-002A PCM vectors');
