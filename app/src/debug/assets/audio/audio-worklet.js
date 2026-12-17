import './audio-dsp.js';

const blockSize = 960;
const capacity = 8;

class AudioProbe extends AudioWorkletProcessor {
  constructor(options) {
    super();
    this.mode = options.processorOptions.mode;
    this.analyzer = new globalThis.AudioDsp.AudioAnalyzer();
    this.ring = Array.from({length: capacity}, () => ({samples: new Float32Array(blockSize)}));
    this.read = this.size = this.dropped = this.calls = this.samples = this.pcm = this.published = 0;
    this.lastFrame = this.lastPost = currentFrame;
    this.epoch = 0;
    this.acked = true;
    this.lastWindow = -1;
    this.phase = this.energy = 0;
    this.port.onmessage = ({data}) => {
      if (data.type === 'ack') {
        this.acked = true;
      } else if (data.type === 'pcm' && data.epoch >= this.epoch) {
        if (this.epoch !== data.epoch) {
          if (this.size) this.port.postMessage({type: 'credit', consumed: this.size, epoch: this.epoch});
          this.epoch = data.epoch;
          this.read = this.size = 0;
          this.analyzer.reset();
        }
        if (this.size === capacity) {
          this.read = (this.read + 1) % capacity;
          this.size--;
          this.dropped++;
        }
        const block = this.ring[(this.read + this.size++) % capacity];
        block.samples.set(data.samples);
        block.session = data.session;
        block.sequence = data.sequence;
        block.state = 'running';
        block.discontinuity = data.discontinuity;
        block.arrival = data.arrival;
      }
    };
  }

  process() {
    this.calls++;
    const quantum = currentFrame - this.lastFrame;
    this.lastFrame = currentFrame;
    this.samples += quantum;
    if (this.mode === 'A') {
      for (let i = 0; i < quantum; i++) {
        const sample = Math.sin(this.phase);
        this.energy += sample * sample;
        this.phase = (this.phase + 2 * Math.PI * 1000 / sampleRate) % (2 * Math.PI);
      }
    }
    let consumed = 0;
    while (this.size) {
      const block = this.ring[this.read];
      this.read = (this.read + 1) % capacity;
      this.size--;
      consumed++;
      this.pcm += block.samples.length;
      const before = this.analyzer.windows;
      this.analyzer.accept(block);
      if (this.analyzer.windows !== before) {
        this.windowFrame = currentFrame;
        this.arrival = block.arrival;
      }
    }
    if (consumed) this.port.postMessage({type: 'credit', consumed, epoch: this.epoch});
    if (this.acked && currentFrame - this.lastPost >= sampleRate / 5) {
      this.lastPost = currentFrame;
      this.acked = false;
      const result = this.analyzer.windows !== this.lastWindow ? this.analyzer.result : null;
      this.lastWindow = this.analyzer.windows;
      this.port.postMessage({
        type: 'sample', epoch: this.epoch, calls: this.calls, samples: this.samples,
        pcm: this.pcm, dropped: this.dropped, windows: this.analyzer.windows,
        frame: currentFrame, time: currentTime, rate: sampleRate, energy: this.energy,
        result, windowFrame: this.windowFrame, arrival: this.arrival, published: ++this.published
      });
    }
    return true;
  }
}

registerProcessor('audio-probe', AudioProbe);
