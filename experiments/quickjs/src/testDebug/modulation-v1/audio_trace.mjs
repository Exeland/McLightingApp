import { AudioAnalyzer } from './audio_analyzer.mjs';
import { MusicAnalysis } from './audio_music_analysis.mjs';
import { ModulationController } from './audio_local_controller.mjs';
import { GeneratorModel, SimulatedTransport } from './audio_generator_model.mjs';
import { AudioModulator } from './audio_modulator.mjs';
import { RATE, SAMPLES } from './audio_protocol.mjs';

export const traceBase = { speed: 100, brightness: 100, color: { r: 255, g: 0, b: 0 } };

export function pcmTrace(pcm, options = {}, simulation = {}) {
  const analyzer = new AudioAnalyzer();
  const music = new MusicAnalysis();
  const controller = new ModulationController(options);
  const legacy = new AudioModulator();
  const commands = [];
  const accents = [];
  const samples = [];
  const transport = new SimulatedTransport(controller, new GeneratorModel(traceBase), (kind, packet, time) => {
    if (kind === 'sent') commands.push([time, packet.body, packet.event?.channel ?? null]);
  });
  controller.start(0, traceBase);
  let frame = 0;
  let direct;
  for (let now = 20; !transport.closed; now += 20) {
    const position = frame * SAMPLES;
    if (position < pcm.length) {
      controller.pcm(now);
      analyzer.accept({ session: 1, sequence: frame, position, state: 'running',
        samples: Float32Array.from(pcm.subarray(position, position + SAMPLES), x => x / 32768) }, (result, end) => {
        const timeMs = Number(end) * 1000 / RATE;
        const analysis = music.update(result, timeMs, controller.config);
        if (analysis.accentStrength) accents.push([Number(end), analysis.accentStrength]);
        controller.ingest(analysis, now);
        direct = legacy.update(result, { session: 1, timeMs });
      });
      frame++;
    }
    transport.tick(now, simulation);
    samples.push([now, transport.sample(), direct]);
  }
  return { accents, commands, samples, state: controller.snapshot() };
}
