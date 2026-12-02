import { test } from 'node:test'
import assert from 'node:assert/strict'
import { startDiagnosis } from './java-diagnosis.js'

const sid = '00000000-0000-4000-8000-000000000001'
const options = { accountId: '42', directionId: 'java', requestId: 'request', port: 1234, isCurrent: () => true }
test('success requires actual PCM handshake after Java start and grant', async () => {
  const calls = []
  const post = async (path, body) => { calls.push([path, body]); return path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : { token: 'g' } }
  let ready
  const pcm = { connectReady: () => new Promise(resolve => { ready = resolve }), stop() {} }
  let settled = false
  const pending = startDiagnosis({ ...options, post, pcm }).then(() => { settled = true })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(settled, false)
  ready(); await pending
  assert.equal(calls.length, 2)
})
test('grant or handshake failure asks Java to abort, never asserts refund', async () => {
  const calls = []
  const post = async (path, body) => {
    calls.push([path, body])
    if (path === '/api/realtime') return { id: sid, status: 'ACTIVE' }
    if (path.endsWith('/grant')) return { token: 'g' }
    throw Error('unknown cost')
  }
  const pcm = { connectReady: async () => { throw Error('handshake failed') }, stop() {} }
  await assert.rejects(startDiagnosis({ ...options, post, pcm }), error => error.message === 'diagnosis connection failed' && error.compensation === 'unconfirmed')
  assert.deepEqual(calls.at(-1), [`/api/realtime/${sid}/abort-before-provider`, { accountId: '42' }])
})
test('account switch never starts or refunds against the new account', async () => {
  let current = true
  const calls = []
  const post = async (path, body) => { calls.push([path, body]); current = false; return { id: sid, status: 'ACTIVE' } }
  await assert.rejects(startDiagnosis({ ...options, post, pcm: { connectReady: async () => {}, stop() {} }, isCurrent: () => current }), error => error.compensation === 'unconfirmed')
  assert.equal(calls.length, 1)
})
test('account switch during PCM handshake stops capture and avoids compensation as the new account', async () => {
  let current = true, stopped = false, rejectReady
  const controller = new AbortController(), calls = []
  const post = async path => { calls.push(path); return path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : { token: 'g' } }
  const pcm = { connectReady: () => new Promise((_, reject) => { rejectReady = reject }), stop() { stopped = true; rejectReady?.(Error('stopped')) } }
  const pending = startDiagnosis({ ...options, post, pcm, signal: controller.signal, isCurrent: () => current })
  await new Promise(resolve => setTimeout(resolve, 0))
  current = false; controller.abort()
  await assert.rejects(pending, error => error.compensation === 'unconfirmed')
  assert.equal(stopped, true)
  assert.equal(calls.length, 2)
})
test('lost start response retries the same request to locate and abort unused reservation', async () => {
  const calls = []
  const post = async (path, body) => {
    calls.push([path, body])
    if (calls.length === 1) throw Error('lost response')
    if (path === '/api/realtime') return { id: sid, status: 'ACTIVE' }
    return { id: sid, status: 'PAUSED' }
  }
  await assert.rejects(startDiagnosis({ ...options, post, pcm: { connectReady: async () => {}, stop() {} } }), error => error.compensation === 'confirmed' && error.sessionId === sid)
  assert.deepEqual(calls[0], calls[1])
  assert.deepEqual(calls[2], [`/api/realtime/${sid}/abort-before-provider`, { accountId: '42' }])
})
test('lost start response after account switch does not retry or abort', async () => {
  let current = true, calls = 0
  const post = async () => { calls++; current = false; throw Error('lost response') }
  await assert.rejects(startDiagnosis({ ...options, post, pcm: { connectReady: async () => {}, stop() {} }, isCurrent: () => current }), error => error.compensation === 'unconfirmed')
  assert.equal(calls, 1)
})
test('cancelled pending start never retries a request that may create a reservation', async () => {
  const controller = new AbortController()
  let calls = 0, rejectStart
  const post = () => { calls++; if (calls > 1) return Promise.reject(Error('unexpected retry')); return new Promise((_, reject) => { rejectStart = reject }) }
  const pending = startDiagnosis({ ...options, post, signal: controller.signal, pcm: { connectReady: async () => {}, stop() {} } })
  controller.abort()
  rejectStart(Error('request failed before reaching server'))
  await assert.rejects(pending, error => error.compensation === 'unconfirmed' && error.sessionId === undefined)
  assert.equal(calls, 1)
})

test('cancelled lost response uses only a read-only lookup and safe abort', async () => {
  const controller = new AbortController(), calls = []; let rejectStart
  const post = (path, body) => { calls.push(['POST',path,body]); if (path === '/api/realtime') return new Promise((_,reject) => { rejectStart=reject }); return Promise.resolve({id:sid,status:'PAUSED'}) }
  const get = async path => { calls.push(['GET',path]); return {id:sid,status:'ACTIVE'} }
  const pending = startDiagnosis({...options,post,get,signal:controller.signal,pcm:{connectReady:async()=>{},stop(){}}})
  controller.abort(); rejectStart(Error('lost'))
  await assert.rejects(pending, error => error.compensation === 'confirmed')
  assert.deepEqual(calls.map(c=>c[0]), ['POST','GET','POST'])
})
test('abort after a successful handshake stops the active microphone', async () => {
  const controller = new AbortController(); let stopped = 0
  const post = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : { token: 'g' }
  await startDiagnosis({ ...options, post, signal: controller.signal, pcm: { connectReady: async () => {}, stop() { stopped++ } } })
  controller.abort()
  assert.equal(stopped, 1)
})
test('old session abort does not stop a newer PCM connection', async () => {
  const old = new AbortController(); let stops = 0
  const pcm = { generation: 1, connectReady: async () => {}, stop() { stops++; this.generation++ } }
  const post = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : { token: 'g' }
  await startDiagnosis({ ...options, post, signal: old.signal, pcm })
  pcm.generation++ // old connection closed; a new connection is active
  old.abort()
  assert.equal(stops, 0)
})
test('a stale start cannot replace a newer connection after its grant arrives late', async () => {
  let releaseA; const grants = new Promise(resolve => { releaseA = resolve }); let connections = 0
  const pcm = { generation: 0, async connectReady() { this.generation++; connections++ }, stop() { this.generation++ } }
  const postA = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : path.endsWith('/grant') ? grants : { id: sid, status: 'PAUSED' }
  const postB = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : { token: 'b' }
  const a = startDiagnosis({ ...options, post: postA, pcm })
  await new Promise(resolve => setTimeout(resolve, 0))
  await startDiagnosis({ ...options, requestId: 'new-request', post: postB, pcm })
  releaseA({ token: 'a' })
  await assert.rejects(a, error => error.compensation === 'confirmed')
  assert.equal(connections, 1)
})
test('superseded start does not abort a session shared by the same request ID', async () => {
  let release; const grant = new Promise(resolve => { release = resolve }); let aborts = 0
  const pcm = { generation: 0, async connectReady() { this.generation++ }, stop() { this.generation++ } }
  const postA = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : path.endsWith('/grant') ? grant : (aborts++, { id: sid, status: 'PAUSED' })
  const postB = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : { token: 'b' }
  const a = startDiagnosis({ ...options, post: postA, pcm })
  await new Promise(resolve => setTimeout(resolve, 0))
  await startDiagnosis({ ...options, post: postB, pcm })
  release({ token: 'a' })
  await assert.rejects(a, error => error.compensation === 'unconfirmed')
  assert.equal(aborts, 0)
})
test('new start closes old microphone immediately while its grant is pending', async () => {
  const previous = new AbortController(); let stopCount = 0
  const pcm = { generation: 0, async connectReady() { this.generation++ }, stop() { stopCount++; this.generation++ } }
  const postA = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : { token: 'a' }
  await startDiagnosis({ ...options, signal: previous.signal, post: postA, pcm })
  let grantResolve; const grant = new Promise(resolve => { grantResolve = resolve })
  const postB = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : grant
  const b = startDiagnosis({ ...options, requestId: 'new', post: postB, pcm })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(stopCount, 1)
  previous.abort()
  assert.equal(stopCount, 1)
  grantResolve({ token: 'b' }); await b
})
test('already cancelled replacement cannot stop the active connection', async () => {
  let stops = 0; const pcm = { generation: 0, async connectReady() { this.generation++ }, stop() { stops++; this.generation++ } }
  const post = async path => path === '/api/realtime' ? { id: sid, status: 'ACTIVE' } : { token: 'g' }
  await startDiagnosis({ ...options, post, pcm })
  const controller = new AbortController(); controller.abort()
  await assert.rejects(startDiagnosis({ ...options, requestId: 'new', post, pcm, signal: controller.signal }))
  assert.equal(stops, 0)
})
