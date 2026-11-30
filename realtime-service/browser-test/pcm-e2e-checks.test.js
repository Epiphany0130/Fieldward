import { test } from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { validateRun, terminate } from './pcm-e2e-checks.js'

const chunk = Buffer.alloc(8192)
for (let i = 0; i < 4096; i++) chunk.writeInt16LE(Math.round(16000 * Math.sin(2 * Math.PI * 440 * i / 16000)), i * 2)
const start = { type: 'pcm_start', encoding: 'pcm_s16le', sample_rate: 16000, channels: 1 }
const valid = () => ({sent: [start, {type:'pcm_chunk', data:chunk.toString('base64')}, {type:'pcm_end'}, start, {type:'interrupt'}, {type:'close'}], received:[{type:'opened'}, {type:'audio_chunk',data:'AA=='}, {type:'turn_complete'}, {type:'interrupted'}], cleanup:{tracks:['ended'],contexts:[{state:'closed',rate:16000}],syntheticState:'closed'}})
test('checks success and rejects missing audio, wrong rate, missing second start and silence', () => {
  assert.doesNotThrow(() => validateRun(valid()))
  for (const mutate of [r => r.received.splice(1, 1), r => r.cleanup.contexts[0].rate=48000, r => r.sent.splice(3, 1), r => r.sent[1].data=Buffer.alloc(8192).toString('base64'), r => r.cleanup.syntheticState='running']) {
    const run=valid(); mutate(run); assert.throws(() => validateRun(run))
  }
})
test('terminates an already exited process and handles spawn failure', async () => {
  const exited=spawn(process.execPath,['-e','']); await new Promise(resolve => exited.once('exit',resolve)); await terminate(exited)
  const missing=spawn('/nonexistent/fieldward-test'); missing.on('error',()=>{}); await new Promise(resolve => missing.once('error',resolve)); await terminate(missing)
})
test('waits for exit after escalating to SIGKILL', async () => {
  const {EventEmitter}=await import('node:events')
  class Stubborn extends EventEmitter {
    exitCode=null; signalCode=null; pid=1; signals=[]
    kill(signal='SIGTERM') { this.signals.push(signal); if(signal==='SIGKILL') setTimeout(()=>{this.signalCode=signal;this.emit('exit')},10); return true }
  }
  const child=new Stubborn(); await terminate(child,20)
  assert.deepEqual(child.signals,['SIGTERM','SIGKILL'])
  assert.equal(child.signalCode,'SIGKILL')
})
