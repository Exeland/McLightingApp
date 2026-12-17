const fs=require('node:fs'),vm=require('node:vm'),assert=require('node:assert/strict');
const path=require('node:path').resolve(__dirname,'../app/src/debug/assets/audio')+'/';
let Processor;
const context=vm.createContext({
  sampleRate:44100,currentFrame:0,currentTime:0,
  AudioWorkletProcessor:class{constructor(){this.port={postMessage:m=>messages.push(m)};}},
  registerProcessor:(name,p)=>{assert.equal(name,'audio-probe');Processor=p;}
});
const messages=[];
vm.runInContext(fs.readFileSync(path+'audio-dsp.js','utf8'),context);
vm.runInContext(fs.readFileSync(path+'audio-worklet.js','utf8').replace(/^import .*;\r?\n/,''),context);
const a=new Processor({processorOptions:{mode:'A'}});
for (const n of [0,64,320,9000]){context.currentFrame=n;context.currentTime=n/44100;a.process();}
assert.equal(a.calls,4);assert.equal(a.samples,9000);assert.ok(a.energy>4000);
const b=new Processor({processorOptions:{mode:'C'}});
for(let n=0;n<3;n++) b.port.onmessage({data:{type:'pcm',epoch:1,session:'s',sequence:n,arrival:42,samples:Float32Array.from({length:960},(_,i)=>.5*Math.sin(2*Math.PI*1000*(n*960+i)/48000))}});
context.currentFrame+=9000;b.process();
const sample=messages.at(-1);
assert.equal(sample.pcm,2880);assert.equal(sample.windows,1);
assert.equal(sample.result.dominantHz,1007.8125);
assert.ok(Math.abs(sample.result.peakDbfs+6.0206)<.01);
b.port.onmessage({data:{type:'ack'}});
b.port.onmessage({data:{type:'pcm',epoch:2,session:'t',sequence:0,arrival:43,samples:new Float32Array(960)}});
context.currentFrame+=9000;b.process();
assert.equal(messages.at(-1).result,null);
console.log('PASS: variable quantum, 44.1 kHz context / 48 kHz PCM, true FFT, session resets.');
