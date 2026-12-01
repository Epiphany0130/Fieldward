import test from 'node:test'
import assert from 'node:assert/strict'
import { createResumeUploadOwner } from '../src/resumeUploadOwner.mjs'

function deferred() { let resolve, reject; const promise = new Promise((a,b) => { resolve=a; reject=b }); return {promise, resolve, reject} }

test('old upload success and failure cannot navigate or expire a replacement account', async () => {
  let owner = 'a'; const events = []
  const guard = createResumeUploadOwner(() => owner)
  const success = deferred(), failure = deferred()
  const first = guard.submit(() => success.promise, value => events.push('navigate:' + value), () => events.push('error'))
  const second = guard.submit(() => failure.promise, value => events.push('navigate:' + value), () => events.push('error'))
  owner = 'b'; guard.invalidate()
  success.resolve('a'); failure.reject(new Error('401'))
  await Promise.all([first, second])
  assert.deepEqual(events, [])
  await guard.submit(async () => 'b', value => events.push('navigate:' + value), () => events.push('error'))
  assert.deepEqual(events, ['navigate:b'])
})

test('switching away and back invalidates prior upload and its cleanup', async () => {
  let owner = 'a'; const events = []
  const guard = createResumeUploadOwner(() => owner)
  const pending = deferred()
  const first = guard.submit(() => pending.promise, () => events.push('navigate'), () => events.push('error'), () => events.push('cleanup'))
  owner = 'b'; guard.invalidate(); owner = 'a'; guard.invalidate()
  pending.resolve('result'); await first
  assert.deepEqual(events, [])
})
