'use strict';
{
  const byId = id => document.getElementById(id);
  const output = byId('experiment-state');
  let run, serial = 0, token;
  function channel(event) {
    globalThis.AudioProbeDiagnostics?.postMessage(JSON.stringify({event, token}));
  }
  window.addEventListener("message", event => {
    if (run?.mode !== "E" || event.data !== "audio001d:" + token || event.ports.length !== 1) return;
    globalThis.AudioProbeTransport.connect(event.ports[0]);
    log("port-ready");
  });
  function log(event, fields = {}) {
    if (!run) return;
    const record = {
      event, mode: run.mode, run: run.id, ms: performance.now(),
      visibility: document.visibilityState, context: run.context?.state, ...fields
    };
    globalThis.AudioProbeDiagnostics?.postMessage(JSON.stringify(record));
    if (event === 'error') output.textContent = fields.reason;
    if (event === 'ready') output.textContent = run.mode + ' ready';
  }

  function stop() {
    if (!run) return;
    log('stop');
    if (run.mode === "E") {
      globalThis.AudioProbeTransport.disconnect();
      channel("port-stop");
      globalThis.AudioProbeTransport.restore();
    }
    clearInterval(run.timer);
    run.node?.port.close();
    void run.context?.close().catch(() => {});
    run = null;
    output.textContent = 'Experiment stopped';
  }

  async function start() {
    stop();
    const mode = byId('experiment-mode').value;
    const current = run = {
      id: ++serial, mode, analyzer: new globalThis.AudioDsp.AudioAnalyzer(),
      revision: -1, epoch: 0, pending: 0, dropped: 0, callbacks: 0, published: 0
    };
    log('start');
    output.textContent = mode + ' starting';
    current.timer = setInterval(() => {
      log('page', {
        callbacks: current.callbacks, windows: current.analyzer.windows,
        pending: current.pending, dropped: current.dropped, published: current.published,
        session: current.session, received: current.received, state: current.state,
        pcm: current.pcm, staleMs: current.arrival == null ? null : performance.now() - current.arrival
      });
    }, 1000);
    if (mode === 'B') { log('ready'); return; }
    try {
      const context = current.context = new AudioContext();
      context.addEventListener('statechange', () => {
        if (current === run) log('state', {rate: context.sampleRate, time: context.currentTime});
      });
      const resume = context.resume();
      await Promise.all([resume, context.audioWorklet.addModule('audio-worklet.js')]);
      if (current !== run) return;
      const node = current.node = new AudioWorkletNode(context, 'audio-probe', {
        numberOfInputs: 1, numberOfOutputs: 0, processorOptions: {mode}
      });
      node.onprocessorerror = () => log('error', {reason: 'AudioWorklet processor error'});
      node.port.onmessage = ({data}) => {
        if (run !== current) return;
        if (data.type === 'credit') {
          current.pending = Math.max(0, current.pending - data.consumed);
          return;
        }
        node.port.postMessage({type: 'ack'});
        const {result, ...sample} = data;
        current.published = sample.published;
        const receivedMs = performance.now();
        const valid = data.epoch === current.epoch && current.arrival != null &&
          receivedMs - current.arrival < 250 && Number.isFinite(data.arrival) &&
          receivedMs - data.arrival < 250;
        if (result && valid) current.result = result;
        log('worklet', {
          ...sample, session: current.session, newResult: Boolean(result), consumedResult: Boolean(result && valid),
          arrivalToConsumerMs: result && valid ? receivedMs - data.arrival : null,
          audioFramesAfterFft: result ? data.frame - data.windowFrame : null,
          frequency: result?.dominantHz
        });
        if (current === run) output.textContent = mode + ' ' + context.state + ' · process ' + data.calls + ' · FFT ' + data.windows;
      };
      log('ready', {rate: context.sampleRate, outputs: node.numberOfOutputs});
      if (mode === 'E') {
        globalThis.AudioProbeTransport.disconnect();
        channel('port-start');
      }
    } catch (error) {
      if (current === run) log('error', {reason: error.message});
    }
  }

  globalThis.AudioExperiment = {
    setToken(value) { token = value; },
    get active() { return run?.mode === 'B' || run?.mode === 'C' || run?.mode === 'E'; },
    get result() {
      if (run?.arrival == null || performance.now() - run.arrival >= 250) return null;
      return run.mode === 'B' ? run.analyzer.result : run.result;
    },
    batch(receiver) {
      if (!run || run.mode === 'A') return;
      run.callbacks++;
      run.session = receiver.http?.session;
      run.state = receiver.http?.state;
      run.received = receiver.stats.received;
      if (run.revision !== receiver.revision) {
        run.revision = receiver.revision;
        run.analyzer.reset();
        run.result = null;
        run.arrival = null;
        run.epoch++;
      }
      receiver.drain(block => {
        const arrival = performance.now();
        run.arrival = arrival;
        if (run.mode === 'B') {
          run.pcm = (run.pcm ?? 0) + block.samples.length;
          run.analyzer.accept(block);
        } else if (run.node && run.pending < 4) {
          run.pending++;
          run.node.port.postMessage({type: 'pcm', epoch: run.epoch, ...block, arrival}, [block.samples.buffer]);
        } else {
          run.dropped++;
          run.result = null;
        }
      });
    }
  };
  byId('experiment-start').onclick = start;
  byId('experiment-stop').onclick = stop;
  document.addEventListener('visibilitychange', () => log('visibility'));
  window.addEventListener('pagehide', stop);
}
