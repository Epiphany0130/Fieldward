import test from 'node:test'
import assert from 'node:assert/strict'
import { performVersionAction } from '../src/resumeVersionAction.ts'

test('uses clicked version when navigation occurs while the baseline loads', async () => {
  let release
  const baseline = new Promise(resolve => { release = resolve })
  let selected = 1
  let requested
  const pending = performVersionAction(selected, () => baseline, () => true, (version, snapshot) => { requested = { version, snapshot } })
  selected = 2
  release({ revision: 3 })
  await pending
  assert.deepEqual(requested, { version: 1, snapshot: { revision: 3 } })
})

test('does not confirm or mutate when owner changes while baseline loads', async () => {
  let release, owner = 'A', confirmed = false, mutated = false
  const pending = performVersionAction(1, () => new Promise(resolve => { release = resolve }), () => { confirmed = true; return true }, () => { mutated = true }, () => owner === 'A')
  owner = 'B'; release({ revision: 1 })
  await pending
  assert.equal(confirmed, false)
  assert.equal(mutated, false)
})

test('does not mutate if owner changes during confirmation', async () => {
  let owner = 'A', mutated = false
  await performVersionAction(1, async () => ({}), () => { owner = 'B'; return true }, () => { mutated = true }, () => owner === 'A')
  assert.equal(mutated, false)
})
