import test from 'node:test'
import assert from 'node:assert/strict'
import { jobMatchCaption } from '../src/jobCachedAnalysis.mjs'

test('before diagnosis even a cached percentage is hidden', () => {
  assert.doesNotMatch(jobMatchCaption('DIAGNOSIS_REQUIRED', { percent: 88 }), /%/)
})

test('verified zero and pending evidence have distinct labels', () => {
  assert.match(jobMatchCaption('ESTIMATE', { percent: 0 }), /覆盖率估算：0%/)
  const pending = jobMatchCaption('ESTIMATE', { percent: null, reason: '尚无项目证据' })
  assert.match(pending, /匹配待核验.*尚无项目证据/)
  assert.doesNotMatch(pending, /%/)
  assert.match(jobMatchCaption('PROCESSING', null), /匹配待核验.*正在/)
})
