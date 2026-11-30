import test from 'node:test'
import assert from 'node:assert/strict'
import { createJobLoadGuard } from '../src/jobLoadGuard.mjs'

test('old owner and older overlapping responses cannot replace current jobs', () => {
  let owner = 'a'
  const guard = createJobLoadGuard(() => owner)
  const a = guard.begin()
  const newerA = guard.begin()
  assert.equal(guard.current(a), false)
  assert.equal(guard.current(newerA), true)
  owner = 'b'
  guard.invalidate()
  assert.equal(guard.current(newerA), false)
  const b = guard.begin()
  assert.equal(guard.current(b), true)
})
