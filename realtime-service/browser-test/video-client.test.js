import { test } from 'node:test'
import { strict as assert } from 'node:assert'
import { VideoClient } from './video-client.js'

test('phone never requests camera and stop clears tracks', async () => {
  let constraints, stopped = 0
  const socket = { readyState: 1, send() {}, close() {} }
  const client = new VideoClient({ getMedia: async c => { constraints = c; return { getTracks: () => [{ stop: () => stopped++ }] } }, makeSocket: () => socket, sample: () => { throw Error('phone sampled') }, onAdvice() {}, onStatus() {} })
  await client.connect({ mode: 'PHONE', port: 1, account: 1, session: 's', grant: 'g' })
  assert.equal(constraints, undefined)
  socket.onmessage({ data: JSON.stringify({ type: 'opened', capabilities: { audio: false, video: false } }) })
  client.stop()
  assert.equal(stopped, 0)
})

test('video sends only after authorization and stops pending sampling', async () => {
  let resolveSample, stopped = 0, sent = []
  const socket = { readyState: 1, bufferedAmount: 0, send: x => sent.push(JSON.parse(x)), close() {} }
  const client = new VideoClient({ getMedia: async () => ({ getTracks: () => [{ stop: () => stopped++ }] }), makeSocket: () => socket, sample: () => new Promise(r => { resolveSample = r }), onAdvice() {}, onStatus() {} })
  await client.connect({ mode: 'VIDEO', port: 1, account: 1, session: 's', grant: 'g' })
  assert.equal(sent.length, 0)
  socket.onopen()
  socket.onmessage({ data: JSON.stringify({ type: 'opened', capabilities: { audio: false, video: true } }) })
  await Promise.resolve()
  client.stop()
  resolveSample({ pixels: new Uint8Array(3), width: 1, height: 1 })
  await Promise.resolve(); await Promise.resolve()
  assert.deepEqual(sent.map(x => x.type), ['open', 'close'])
  assert.equal(stopped, 1)
})

test('frame limit closes the tracks after last advice', async () => {
  let stopped = 0, sent = [], callback
  const oldTimer = globalThis.setTimeout, oldClear = globalThis.clearTimeout
  globalThis.setTimeout = fn => { callback = fn; return 1 }; globalThis.clearTimeout = () => {}
  try {
    const socket = { readyState: 1, bufferedAmount: 0, send: x => sent.push(JSON.parse(x)), close() {} }
    const client = new VideoClient({ getMedia: async () => ({ getTracks: () => [{ stop: () => stopped++ }] }), makeSocket: () => socket, sample: async () => ({pixels: new Uint8Array(3), width: 1, height: 1}), onAdvice() {}, onStatus() {} })
    await client.connect({ mode:'VIDEO', port:1, account:1, session:'s', grant:'g' })
    socket.onmessage({data: JSON.stringify({type:'opened', capabilities:{audio:false,video:true}})})
    await Promise.resolve(); await Promise.resolve()
    for (let i=1;i<10;i++) { await callback(); await Promise.resolve() }
    for (let i=0;i<10;i++) socket.onmessage({data: JSON.stringify({type:'advice', presentationAdvice:'test'})})
    assert.equal(sent.filter(x => x.type === 'frame').length, 10)
    assert.equal(stopped, 1)
  } finally { globalThis.setTimeout = oldTimer; globalThis.clearTimeout = oldClear }
})

test('stop closes and releases socket when sending close throws', async () => {
  let closed = 0, stopped = 0
  const socket = { readyState: 1, send() { throw Error('send failed') }, close() { closed++ } }
  const client = new VideoClient({ getMedia: async () => ({getTracks: () => [{stop: () => stopped++}]}), makeSocket: () => socket, sample() {}, onAdvice() {}, onStatus() {} })
  await client.connect({ mode: 'VIDEO', port: 1, account: 1, session: 's', grant: 'g' })
  client.stop()
  assert.equal(stopped, 1)
  assert.equal(closed, 1)
  assert.equal(client.socket, undefined)
})
