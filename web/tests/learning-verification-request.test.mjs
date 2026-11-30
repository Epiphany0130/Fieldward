import test from 'node:test'
import assert from 'node:assert/strict'
import { finishVerification } from '../src/learningVerificationRequest.mjs'

function storage(initial) {
  const entries = new Map(Object.entries(initial))
  return { getItem: key => entries.get(key) ?? null, setItem: (key, value) => entries.set(key, value), removeItem: key => entries.delete(key) }
}

test('successful grading clears only its own idempotency key so a later verification gets a new question', async () => {
  const items = storage({ key: 'old', other: 'other-request' })
  const result = await finishVerification(items, 'key', 'old', async () => ({ outcome: 'PASSED' }))
  assert.equal(result.outcome, 'PASSED')
  assert.equal(items.getItem('key'), null)
  assert.equal(items.getItem('other'), 'other-request')
})

test('failed grading retains the request key for a safe retry', async () => {
  const items = storage({ key: 'old' })
  await assert.rejects(finishVerification(items, 'key', 'old', async () => { throw new Error('offline') }))
  assert.equal(items.getItem('key'), 'old')
})

test('late success does not clear a newer request for the same topic', async () => {
  const items = storage({ key: 'old' })
  await finishVerification(items, 'key', 'old', async () => { items.setItem('key', 'new'); return {} })
  assert.equal(items.getItem('key'), 'new')
})
