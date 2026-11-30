import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createCareerRequestGuard } from '../src/careerRequestGuard.mjs'

test('account changes invalidate delayed success and errors including switch-back', async () => {
  let owner = 'A'
  const guard = createCareerRequestGuard(() => owner)
  const first = guard.begin()
  owner = 'B'; guard.invalidate()
  assert.equal(guard.current(first), false)
  owner = 'A'; guard.invalidate()
  assert.equal(guard.current(first), false)
  assert.equal(guard.current(guard.begin()), true)
})

test('new loads supersede old loads without invalidating independent submissions', () => {
  const guard = createCareerRequestGuard(() => 'A')
  const operation = guard.begin()
  const old = guard.beginLoad()
  const fresh = guard.beginLoad()
  assert.equal(guard.current(old), false)
  assert.equal(guard.current(fresh), true)
  assert.equal(guard.current(operation), true)
  guard.invalidate()
  assert.equal(guard.current(fresh), false)
  assert.equal(guard.current(operation), false)
})
