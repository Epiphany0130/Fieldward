import test from 'node:test'
import assert from 'node:assert/strict'
import { createJobLoadGuard } from '../src/jobLoadGuard.mjs'

test('pending application writes invalidate old polls and hold later polls until refresh', () => {
  let owner = 'a'
  const guard = createJobLoadGuard(() => owner)
  const before = guard.begin()
  const mutation = guard.beginMutation()
  assert.equal(guard.current(before), false)
  const during = guard.begin()
  assert.equal(guard.current(during), false)
  assert.equal(guard.finishMutation(mutation), true)
  assert.equal(guard.current(during), false)
  assert.equal(guard.current(guard.begin()), true)
  const stale = guard.beginMutation()
  owner = 'b'; guard.invalidate()
  assert.equal(guard.mutationCurrent(stale), false)
  assert.equal(guard.finishMutation(stale), false)
  assert.equal(guard.current(guard.begin()), true)
})

test('overlapping application writes refresh only after all finish', () => {
  const guard = createJobLoadGuard(() => 'a')
  const first = guard.beginMutation(), second = guard.beginMutation()
  assert.equal(guard.finishMutation(first), false)
  assert.equal(guard.current(guard.begin()), false)
  assert.equal(guard.finishMutation(second), true)
  assert.equal(guard.current(guard.begin()), true)
})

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
