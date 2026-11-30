import test from 'node:test'
import assert from 'node:assert/strict'
import { jobFreshnessLabel } from '../src/jobFreshness.mjs'

test('last seen and pending state are distinct from source closure', () => {
  const seen = '2026-11-30T08:00:00Z'
  assert.match(jobFreshnessLabel(seen, false), /^来源最近收录时间：/)
  assert.doesNotMatch(jobFreshnessLabel(seen, false), /待核验|核验于/)
  assert.match(jobFreshnessLabel(seen, true), /待核验，最近未能确认该岗位仍在来源中/)
  assert.doesNotMatch(jobFreshnessLabel(seen, true), /已下架|已关闭/)
})
