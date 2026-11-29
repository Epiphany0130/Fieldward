import { test } from 'node:test'
import assert from 'node:assert/strict'
import { FakeRealtimeClient } from './client.js'

test('video permission, media, disconnect cleanup and fresh reconnect', async () => {
  const constraints = [], sockets = [], tracks = [], statuses = []
  const client = new FakeRealtimeClient({
    getMedia: async c => { constraints.push(c); const track = { stopped: false, stop() { this.stopped = true } }; tracks.push(track); return { getTracks: () => [track] } },
    makeSocket: () => { const s = { readyState: 1, sent: [], send(v) { this.sent.push(JSON.parse(v)) }, close() { this.readyState = 3 } }; sockets.push(s); return s },
    makeRecorder: () => ({ state: 'inactive', start() { this.state = 'recording' }, stop() { this.state = 'inactive' } }),
    onStatus: s => statuses.push(s),
  })
  const args = { port: 1234, account: 1, session: 'session', grant: 'one', mode: 'VIDEO' }
  await client.connect(args)
  assert.deepEqual(constraints[0], { audio: true, video: true })
  sockets[0].onopen()
  assert.equal(sockets[0].sent[0].grant, 'one')
  sockets[0].onmessage({ data: '{"type":"opened"}' })
  await client.recorder.ondataavailable({ data: new Blob(['abc']) })
  assert.deepEqual(sockets[0].sent[1], { type: 'media', sequence: 0, data: 'YWJj' })
  sockets[0].onclose()
  assert.equal(tracks[0].stopped, true)
  assert.equal(client.recorder, undefined)
  await client.connect({ ...args, grant: 'two', mode: 'PHONE' })
  sockets[1].onopen()
  assert.equal(sockets[1].sent[0].grant, 'two')
  assert.deepEqual(constraints[1], { audio: true, video: false })
  client.stop()
  assert.equal(tracks[1].stopped, true)
})

test('late permission is stopped after cancellation', async () => {
  let resolve, stopped = false
  const client = new FakeRealtimeClient({ getMedia: () => new Promise(r => { resolve = r }), makeSocket: () => { throw Error('unexpected') }, onStatus: () => {} })
  const pending = client.connect({ mode: 'VIDEO' })
  client.stop()
  resolve({ getTracks: () => [{ stop: () => { stopped = true } }] })
  await pending
  assert.equal(stopped, true)
})

test('media chunks are sent in capture order when conversions finish out of order', async () => {
  let recorder, resolveFirst
  const socket = { readyState: 1, sent: [], send(v) { this.sent.push(JSON.parse(v)) }, close() {} }
  const client = new FakeRealtimeClient({
    getMedia: async () => ({ getTracks: () => [] }), makeSocket: () => socket,
    makeRecorder: () => (recorder = { state: 'inactive', start() { this.state = 'recording' }, stop() { this.state = 'inactive' } }),
    onStatus: () => {},
  })
  await client.connect({ port: 1, account: 1, session: 's', grant: 'g', mode: 'PHONE' })
  socket.onmessage({ data: '{"type":"opened"}' })
  const first = recorder.ondataavailable({ data: { size: 1, arrayBuffer: () => new Promise(r => { resolveFirst = r }) } })
  const second = recorder.ondataavailable({ data: { size: 1, arrayBuffer: async () => new Uint8Array([2]).buffer } })
  await new Promise(resolve => setTimeout(resolve, 0))
  resolveFirst(new Uint8Array([1]).buffer)
  await Promise.all([first, second])
  assert.deepEqual(socket.sent, [
    { type: 'media', sequence: 0, data: 'AQ==' },
    { type: 'media', sequence: 1, data: 'Ag==' },
  ])
  client.stop()
})

test('recorder and conversion errors release devices', async () => {
  for (const errorKind of ['recorder', 'conversion']) {
    let stopped = false, recorder
    const socket = { readyState: 1, send() {}, close() { this.readyState = 3 } }
    const client = new FakeRealtimeClient({
      getMedia: async () => ({ getTracks: () => [{ stop() { stopped = true } }] }),
      makeSocket: () => socket,
      makeRecorder: () => (recorder = { state: 'inactive', start() { this.state = 'recording' }, stop() { this.state = 'inactive' } }),
      onStatus: () => {},
    })
    await client.connect({ port: 1, account: 1, session: 's', grant: 'g', mode: 'VIDEO' })
    socket.onmessage({ data: '{"type":"opened"}' })
    if (errorKind === 'recorder') recorder.onerror(new Error('recorder failed'))
    else await recorder.ondataavailable({ data: { size: 1, arrayBuffer: async () => { throw Error('conversion failed') } } })
    assert.equal(stopped, true, errorKind)
    assert.equal(client.stream, undefined)
    assert.equal(socket.readyState, 3)
  }
})
