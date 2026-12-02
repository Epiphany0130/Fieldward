import test from 'node:test'
import assert from 'node:assert/strict'
import { desktopRecording } from '../src/desktopRecording.mjs'

test('late microphone permission after cancel releases tracks and sends nothing', async () => {
  let allow, stopped=0
  const rec=desktopRecording(() => new Promise(resolve=>{allow=resolve}), () => assert.fail('opened after close'))
  const pending=rec.start()
  rec.cancel()
  allow({getTracks:()=>[{stop:()=>stopped++}]})
  await assert.rejects(pending)
  assert.equal(stopped,1)
})

test('stopping yields PCM in capture order and releases the device', async () => {
  let closed=0
  const rec=desktopRecording(async()=>({getTracks:()=>[{stop:()=>closed++}]}),
    async (_stream, emit)=>{emit(Uint8Array.of(7,8)); emit(Uint8Array.of(9,10));return {stop(){closed++}}})
  await rec.start()
  assert.deepEqual([...new Uint8Array(await rec.finish().arrayBuffer())],[7,8,9,10])
  assert.equal(closed,2)
  assert.equal(rec.finish().size,0)
})
