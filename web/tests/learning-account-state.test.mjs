import test from 'node:test'
import assert from 'node:assert/strict'
import { createOwnerLoader } from '../src/learningOwnerLoader.mjs'

test('account switch immediately clears old data and discards delayed responses', async () => {
  let resolveOld
  const old = new Promise(resolve => { resolveOld = resolve })
  const state = { owner: 'a', snapshot: { secret: 'a' }, challenges: ['a'], error: '' }
  const loader = createOwnerLoader(state, owner => owner === 'a' ? old : Promise.resolve([{ secret: 'b' }, ['b']]))
  const first = loader('a')
  const second = loader('b')
  assert.equal(state.snapshot, undefined)
  assert.deepEqual(state.challenges, [])
  await second
  resolveOld([{ secret: 'stale' }, ['stale']])
  await first
  assert.deepEqual(state.snapshot, { secret: 'b' })
  assert.deepEqual(state.challenges, ['b'])
})

test('direction switch uses the new route and discards the old route response', async () => {
  let resolveOld
  const old = new Promise(resolve => { resolveOld = resolve })
  const state = { owner: 'a', snapshot: undefined, challenges: [], error: '' }
  const loader = createOwnerLoader(state, (owner, direction) => direction === 'java' ? old : Promise.resolve([{ direction }, []]))
  const first = loader('a', 'java')
  const second = loader('a', 'ai')
  await second
  resolveOld([{ direction: 'java' }, []])
  await first
  assert.deepEqual(state.snapshot, { direction: 'ai' })
})
