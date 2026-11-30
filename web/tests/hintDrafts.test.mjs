import { test } from 'node:test'
import assert from 'node:assert/strict'
import { syncHintDrafts, isHintDirty } from '../src/hintDrafts.mjs'

test('reload preserves only unsaved drafts and refreshes clean inputs', () => {
  const baseline = { '1:graduation': '2027', '2:location': '北京' }
  const drafts = { '1:graduation': '2028', '2:location': '北京' }
  const loaded = [{ jobId: 1, field: 'graduation', userValue: '2026' }, { jobId: 2, field: 'location', userValue: '上海' }]
  const synced = syncHintDrafts(loaded, drafts, baseline)
  assert.deepEqual(synced, { drafts: { '1:graduation': '2028', '2:location': '上海' }, baseline: { '1:graduation': '2026', '2:location': '上海' } })
  assert.equal(isHintDirty('1:graduation', synced.drafts, synced.baseline), true)
  assert.equal(isHintDirty('2:location', synced.drafts, synced.baseline), false)
})
