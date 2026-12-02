import { test } from 'node:test'
import assert from 'node:assert/strict'
import { PcmClient } from './pcm-client.js'

test('connectReady waits for opened and completed capture setup', async () => {
  const socket = { readyState: 1, send() {}, close() {} }
  let captureReady
  const client = new PcmClient({ getMedia: async () => ({ getTracks: () => [] }), makeSocket: () => socket,
    makeCapture: () => new Promise(resolve => { captureReady = resolve }), onStatus() {} })
  let settled = false
  const pending = client.connectReady({ port: 1 }).then(() => { settled = true })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(settled, false)
  socket.onmessage({ data: '{"type":"opened"}' })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(settled, false)
  captureReady({ stop() {} }); await pending
  assert.equal(settled, true)
  client.stop()
})

test('connectReady rejects on device denial and explicit stop', async () => {
  const denied = new PcmClient({ getMedia: async () => { throw Error('denied') }, onStatus() {} })
  await assert.rejects(denied.connectReady({ port: 1 }))
  let release
  const client = new PcmClient({ getMedia: () => new Promise(resolve => { release = resolve }), onStatus() {} })
  const pending = client.connectReady({ port: 1 })
  client.stop()
  await assert.rejects(pending)
  release({ getTracks: () => [] })
})

test('connectReady rejects when media API throws synchronously', async () => {
  const client = new PcmClient({ getMedia: () => { throw Error('missing media API') }, onStatus() {} })
  await assert.rejects(client.connectReady({ port: 1 }))
})

test('late capture callback from a previous session cannot send audio to a new session', async () => {
  const callbacks = [], sockets = []
  const client = new PcmClient({
    getMedia: async () => ({ getTracks: () => [] }),
    makeSocket: () => { const socket = { readyState: 1, sent: [], send(value) { this.sent.push(JSON.parse(value)) }, close() { this.readyState = 3 } }; sockets.push(socket); return socket },
    makeCapture: async (_, emit) => { callbacks.push(emit); return { stop() {} } },
    onStatus() {},
  })
  await client.connect({ port: 1 }); await sockets[0].onmessage({ data: '{"type":"opened"}' })
  await client.connect({ port: 1 }); await sockets[1].onmessage({ data: '{"type":"opened"}' })
  client.startTurn()
  callbacks[0](new Uint8Array([1, 2]))
  assert.equal(sockets[1].sent.filter(item => item.type === 'pcm_chunk').length, 0)
  callbacks[1](new Uint8Array([3, 4]))
  assert.deepEqual(sockets[1].sent.at(-1), { type: 'pcm_chunk', sequence: 0, data: 'AwQ=' })
  client.stop()
})

test('PCM turn sends explicit format and binary chunks, plays response, releases resources', async () => {
  let stopped = 0, capture, played
  const socket = { readyState: 1, sent: [], send(value) { this.sent.push(JSON.parse(value)) }, close() { this.readyState = 3 } }
  const client = new PcmClient({
    getMedia: async () => ({ getTracks: () => [{ stop() { stopped++ } }] }),
    makeSocket: () => socket,
    makeCapture: async (stream, emit) => (capture = { emit, stop() { stopped++ } }),
    playAudio: audio => { played = audio }, onStatus: () => {},
  })
  await client.connect({ port: 1, account: 1, session: 's', grant: 'g' })
  socket.onopen()
  socket.onmessage({ data: JSON.stringify({ type: 'opened' }) })
  await new Promise(resolve => setTimeout(resolve, 0))
  client.startTurn()
  capture.emit(new Uint8Array([1, 2]))
  client.endTurn()
  capture.emit(new Uint8Array([3, 4]))
  assert.deepEqual(socket.sent.slice(1), [
    { type: 'pcm_start', encoding: 'pcm_s16le', sample_rate: 16000, channels: 1 },
    { type: 'pcm_chunk', sequence: 0, data: 'AQI=' },
    { type: 'pcm_chunk', sequence: 1, data: 'AwQ=' }, { type: 'pcm_end' },
  ])
  socket.onmessage({ data: JSON.stringify({ type: 'audio_chunk', sequence: 0, data: 'AQI=' }) })
  socket.onmessage({ data: JSON.stringify({ type: 'turn_complete', understanding_usage: { total_tokens: 2 }, tts_usage: { total_tokens: 3 } }) })
  assert.deepEqual([...played], [1, 2])
  client.stop()
  assert.equal(stopped, 2)
})

test('late capture initialization is stopped after disconnect', async () => {
  let resolveCapture, stopped = 0
  const socket = { readyState: 1, send() {}, close() {} }
  const client = new PcmClient({ getMedia: async () => ({ getTracks: () => [{ stop() { stopped++ } }] }), makeSocket: () => socket,
    makeCapture: () => new Promise(resolve => { resolveCapture = resolve }), onStatus: () => {} })
  await client.connect({ port: 1 })
  socket.onmessage({ data: '{"type":"opened"}' })
  await new Promise(resolve => setTimeout(resolve, 0))
  client.stop()
  resolveCapture({ stop() { stopped++ } })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(stopped, 2)
})

test('interrupt suppresses late audio and stops playback', async () => {
  let capture, stops = 0, plays = 0
  const socket = { readyState: 1, send() {}, close() {} }
  const client = new PcmClient({ getMedia: async () => ({ getTracks: () => [] }), makeSocket: () => socket,
    makeCapture: async () => (capture = { stop() {} }), onStatus() {}, playAudio() { plays++ }, stopAudio() { stops++ } })
  await client.connect({ port: 1 })
  socket.onmessage({ data: '{"type":"opened"}' })
  await new Promise(resolve => setTimeout(resolve, 0))
  client.startTurn(); client.endTurn(); client.interrupt()
  socket.onmessage({ data: '{"type":"audio_chunk","sequence":0,"data":"AQI="}' })
  socket.onmessage({ data: '{"type":"turn_complete"}' })
  assert.equal(plays, 0)
  assert.ok(stops >= 1)
  client.stop()
})

test('end waits for final capture callback before ending turn', async () => {
  let emit
  const socket = { readyState: 1, sent: [], send(v) { this.sent.push(JSON.parse(v)) }, close() {} }
  const client = new PcmClient({ getMedia: async () => ({ getTracks: () => [] }), makeSocket: () => socket,
    makeCapture: async (_, cb) => { emit = cb; return { stop() {} } }, onStatus() {} })
  await client.connect({ port: 1 }); socket.onmessage({ data: '{"type":"opened"}' })
  await new Promise(resolve => setTimeout(resolve, 0))
  client.startTurn(); client.endTurn()
  assert.equal(socket.sent.some(value => value.type === 'pcm_end'), false)
  emit(new Uint8Array([1, 2]))
  assert.deepEqual(socket.sent.slice(-2).map(value => value.type), ['pcm_chunk', 'pcm_end'])
  client.stop()
})

test('disconnect aborts capture initialization immediately', async () => {
  let signal
  const socket = { readyState: 1, send() {}, close() {} }
  const client = new PcmClient({ getMedia: async () => ({ getTracks: () => [] }), makeSocket: () => socket,
    makeCapture: (_, __, s) => { signal = s; return new Promise(() => {}) }, onStatus() {} })
  await client.connect({ port: 1 }); socket.onmessage({ data: '{"type":"opened"}' })
  client.stop()
  assert.equal(signal.aborted, true)
})

test('abort closes AudioContext while resume is pending', async () => {
  const { makePcmCapture } = await import('./pcm-client.js')
  const old = globalThis.AudioContext
  let closes = 0, disconnected = 0
  class Context {
    sampleRate = 16000
    destination = {}
    createMediaStreamSource() { return { connect() {}, disconnect() { disconnected++ } } }
    createScriptProcessor() { return { connect() {}, disconnect() { disconnected++ } } }
    resume() { return new Promise(() => {}) }
    close() { closes++; return Promise.resolve() }
  }
  globalThis.AudioContext = Context
  try {
    const abort = new AbortController()
    void makePcmCapture({}, () => {}, abort.signal)
    abort.abort()
    assert.equal(closes, 1)
    assert.equal(disconnected, 2)
  } finally { globalThis.AudioContext = old }
})

test('old capture rejection cannot close a newer connection', async () => {
  let rejectOld, calls = 0
  const sockets = []
  const client = new PcmClient({ getMedia: async () => ({ getTracks: () => [] }),
    makeSocket: () => { const socket = { readyState: 1, send() {}, close() { this.readyState = 3 } }; sockets.push(socket); return socket },
    makeCapture: () => ++calls === 1 ? new Promise((_, reject) => { rejectOld = reject }) : Promise.resolve({ stop() {} }), onStatus() {} })
  await client.connect({ port: 1 }); sockets[0].onmessage({ data: '{"type":"opened"}' })
  await client.connect({ port: 1 }); sockets[1].onmessage({ data: '{"type":"opened"}' })
  rejectOld(Error('aborted'))
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(sockets[1].readyState, 1)
  client.stop()
})

test('completing a diagnosis sends one request while idle and closes devices before acknowledgement', async () => {
  const frames = [], statuses = []
  let stopped = false
  const socket = { readyState: 1, send(value) { frames.push(JSON.parse(value)) }, close() { this.readyState = 3 } }
  const client = new PcmClient({
    getMedia: async () => ({ getTracks: () => [{ stop() { stopped = true } }] }),
    makeSocket: () => socket, makeCapture: async () => ({ stop() {} }),
    onStatus: status => statuses.push(status), playAudio() {},
  })
  await client.connect({ port: 1 })
  await socket.onmessage({ data: '{"type":"opened"}' })
  client.startTurn()
  client.completeDiagnosis()
  assert.equal(frames.some(frame => frame.type === 'complete'), false)
  client.sendChunk(new Uint8Array([1, 2]))
  client.finishTurn()
  await socket.onmessage({ data: '{"type":"turn_complete"}' })
  client.completeDiagnosis()
  client.completeDiagnosis()
  client.interrupt()
  client.startTurn()
  assert.equal(stopped, true)
  assert.equal(socket.readyState, 1)
  const complete = frames.at(-1)
  assert.equal(complete.type, 'complete')
  assert.equal(frames.filter(frame => frame.type === 'complete').length, 1)
  assert.match(complete.finish_request, /^[a-f0-9-]{36}$/)
  assert.match(complete.report_event, /^[a-f0-9-]{36}$/)
  await socket.onmessage({ data: '{"type":"completed"}' })
  assert.equal(stopped, true)
  assert.equal(socket.readyState, 3)
  assert.match(statuses.at(-1), /诊断报告已完成/)
})


test('report timeout closes the socket and a late acknowledgement cannot affect a new session', async t => {
  t.mock.timers.enable({apis: ['setTimeout']})
  const sockets = [], statuses = []
  const client = new PcmClient({
    getMedia: async () => ({getTracks: () => []}),
    makeSocket: () => {
      const socket = {readyState: 1, send() {}, close() { this.readyState = 3 }}
      sockets.push(socket)
      return socket
    },
    makeCapture: async () => ({stop() {}}),
    onStatus: value => statuses.push(value),
  })
  await client.connect({port: 1})
  const lateMessage = sockets[0].onmessage
  await lateMessage({data: '{"type":"opened"}'})
  client.completeDiagnosis()
  t.mock.timers.tick(36000)
  assert.equal(sockets[0].readyState, 3)
  assert.match(statuses.at(-1), /报告.*未确认/)
  await client.connect({port: 2})
  await sockets[1].onmessage({data: '{"type":"opened"}'})
  const status = statuses.at(-1)
  await lateMessage({data: '{"type":"completed"}'})
  assert.equal(sockets[1].readyState, 1)
  assert.equal(statuses.at(-1), status)
  client.stop()
})

test('ten seconds ends the current answer at the PCM boundary and keeps the call available', async () => {
  const frames = []
  const socket = { readyState: 1, send(data) { frames.push(JSON.parse(data)) }, close() { this.readyState = 3 } }
  let capture
  const client = new PcmClient({
    getMedia: async () => ({ getTracks: () => [] }), makeSocket: () => socket,
    makeCapture: async (_, emit) => { capture = emit; return { stop() {} } },
    onStatus() {}, playAudio() {},
  })
  await client.connect({ port: 1 })
  await socket.onmessage({ data: '{"type":"opened"}' })
  client.startTurn()
  for (let i = 0; i < 41; i++) capture(new Uint8Array(8192).fill(i))
  const chunks = frames.filter(frame => frame.type === 'pcm_chunk')
  assert.equal(chunks.length, 40)
  assert.deepEqual(Buffer.from(chunks[39].data,'base64'), Buffer.alloc(512,39))
  assert.equal(frames.filter(frame => frame.type === 'pcm_end').length, 1)
  assert.equal(frames.at(-1).type, 'pcm_end')
  assert.equal(socket.readyState, 1)
  await socket.onmessage({data:'{"type":"turn_complete"}'})
  client.startTurn()
  assert.equal(frames.at(-1).type, 'pcm_start')
  client.stop()
})

test('phone and video calls request the selected devices and send only the anonymous video categories', async () => {
  for (const mode of ['PHONE','VIDEO']) {
    const constraints = [], frames = [], tracks = []
    let samples=0
    const socket={readyState:1,send(value){frames.push(JSON.parse(value))},close(){}}
    const client=new PcmClient({
      getMedia: async options => {
        constraints.push(options)
        for (const kind of options.video ? ['video','audio'] : ['audio']) tracks.push({kind, stopped:false, stop(){this.stopped=true}})
        return {getTracks:()=>tracks,getVideoTracks:()=>tracks.filter(t=>t.kind==='video')}
      },
      sampleLighting: async () => { samples++; return {lighting:'DARK',framing:'EDGE',landmarks:['never send']} },
      makeSocket:()=>socket, makeCapture:async()=>({stop(){}}),onStatus(){},
    })
    await client.connect({port:1,account:1,session:'s',grant:'g',mode})
    socket.onopen()
    assert.deepEqual(constraints,[{audio:true,video:mode==='VIDEO'}])
    assert.equal(samples,mode==='VIDEO'?1:0)
    assert.deepEqual(frames[0],{type:'open',account_id:1,session_id:'s',grant:'g',mode,...(mode==='VIDEO'?{lighting:'DARK',framing:'EDGE'}:{})})
    if (mode==='VIDEO') assert(tracks.find(t=>t.kind==='video').stopped)
    client.stop()
    assert(tracks.every(track=>track.stopped))
  }
})

test('denied video permission rejects the attempt before opening transport', async () => {
  const seen=[]
  const client=new PcmClient({
    getMedia:async options=>{ seen.push(options); throw new DOMException('denied','NotAllowedError') },
    sampleLighting:()=>{ throw Error('unexpected frame') },
    makeSocket:()=>{ throw Error('unexpected socket') },onStatus(){},
  })
  await assert.rejects(client.connectReady({mode:'VIDEO',port:1}))
  assert.deepEqual(seen,[{audio:true,video:true}])
  assert.equal(client.socket,undefined)
})

test('leaving before the video sample completes closes both devices and suppresses a late handshake', async () => {
  let started, resolveSample, sockets=0
  const sampling=new Promise(resolve=>{started=resolve})
  const tracks=['audio','video'].map(kind=>({kind,stopped:false,stop(){this.stopped=true}}))
  const client=new PcmClient({
    getMedia:async()=>({getTracks:()=>tracks,getVideoTracks:()=>tracks.filter(t=>t.kind==='video')}),
    sampleLighting:async (_,signal)=>{started(signal);return new Promise(resolve=>{resolveSample=resolve})},
    makeSocket:()=>{sockets++},onStatus(){},
  })
  const connected=client.connectReady({port:1,mode:'VIDEO'})
  const signal=await sampling
  client.stop()
  await assert.rejects(connected)
  assert(signal.aborted)
  assert(tracks.every(track=>track.stopped))
  resolveSample('EVEN')
  await new Promise(resolve=>setImmediate(resolve))
  assert.equal(sockets,0)
})

test('fixture-only phone sends a selected answer without requesting devices or opening a capture', async () => {
  const sent = []
  const socket = {readyState:1, send: value => sent.push(JSON.parse(value)), close() {}}
  let completed
  const client = new PcmClient({fixtureOnly:true, makeSocket: () => socket,
    onTurnComplete(text) { completed=text }, playAudio() { throw Error('empty audio playback') },
    getMedia() { throw Error('fixture requested a device') }, makeCapture() { throw Error('fixture captured audio') },
    onStatus() {}})
  const ready = client.connectReady({port:1, mode:'PHONE'})
  await new Promise(resolve => setTimeout(resolve,0))
  assert.ok(client.socket)
  socket.onopen()
  assert.equal(sent[0].fixtureOnly,true)
  await socket.onmessage({data:'{"type":"opened"}'})
  await ready
  client.startTurn()
  client.submitFixture('sql-index')
  client.submitFixture('sql-index')
  assert.deepEqual(sent.slice(1), [{type:'fixture_answer', answer:'sql-index'}])
  await socket.onmessage({data:'{"type":"turn_complete","question":"下一题？"}'})
  assert.equal(completed,'下一题？')
  assert.equal(client.socket,socket)
  client.stop()
})

test('fixture interview video samples a local frame without opening the microphone', async () => {
  const requested = [], sent = []
  const camera = {stop() { this.stopped = true }}
  const socket = {readyState:1, send(value) { sent.push(JSON.parse(value)) }, close() {}}
  const client = new PcmClient({fixtureOnly:true, allowFixtureVideo:true,
    getMedia: async options => { requested.push(options); return {getTracks:()=>[camera],getVideoTracks:()=>[camera]} },
    sampleLighting: async () => ({lighting:'EVEN',framing:'UNASSESSED'}),
    makeSocket:()=>socket, makeCapture(){throw Error('unexpected microphone')}, onStatus() {}})
  await client.connect({port:1,mode:'VIDEO'})
  assert.deepEqual(requested,[{audio:false,video:true}])
  assert.equal(camera.stopped,true)
  socket.onopen()
  assert.equal(sent[0].lighting,'EVEN')
  assert.equal(sent[0].fixtureOnly,true)
  client.stop()
})
