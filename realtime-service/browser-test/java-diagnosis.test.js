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
