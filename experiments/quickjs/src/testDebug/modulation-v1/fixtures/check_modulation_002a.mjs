import { pcmTrace } from '../audio_trace.mjs';
import { profile, vectors } from './modulation-002a-vectors.mjs';

export function checkModulation002A(readPcm) {
  for (const vector of vectors) {
    const { accents, commands, state } = pcmTrace(readPcm(vector.file), profile.options, profile.simulation);
    if (accents.length !== vector.accents.length || accents.some(([sample, strength], index) =>
      sample !== vector.accents[index][0] || Math.abs(strength - vector.accents[index][1]) > 1e-8))
      throw Error(vector.name + ': accent timings or strengths');
    if (JSON.stringify(commands) !== JSON.stringify(vector.commands) ||
        JSON.stringify(state.stats) !== JSON.stringify(vector.counters) || state.reason !== vector.stop)
      throw Error(vector.name + ': command trace, counters or stop reason');
  }
  return vectors.length;
}
