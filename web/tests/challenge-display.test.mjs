import test from 'node:test'
import assert from 'node:assert/strict'
import { challengeLabel } from '../src/challengeDisplay.mjs'

test('labels job, career report and diagnosis challenges using their actual source', () => {
  assert.equal(challengeLabel({jobVersionId: 1, requirementTitle:'SQL', requirementText:'熟悉 SQL'}), '岗位要求「SQL」：熟悉 SQL')
  assert.equal(challengeLabel({assessmentId: 2, reportExcerpt:'能力不足'}), '职业报告原文「能力不足」')
  assert.equal(challengeLabel({diagnosisSessionId:'abc', reportExcerpt:'经验不足'}), '诊断报告原文「经验不足」')
})

test('reassessment remains a bounded AI estimate and retains uncertainty', async () => {
  const { reassessmentLabel } = await import('../src/challengeDisplay.mjs')
  assert.match(reassessmentLabel('CONFLICTS', 'PASSED'), /AI 估计.*冲突.*通过/)
  assert.match(reassessmentLabel('ALIGNS', 'NEEDS_PRACTICE'), /AI 估计.*一致.*练习/)
  assert.match(reassessmentLabel('UNCERTAIN', 'PASSED'), /仍待核实/)
})

test('report corrections are scoped to the viewed assessment', async () => {
  const { reportReassessments } = await import('../src/challengeDisplay.mjs')
  const revisions = [{assessmentId: 9, reassessmentRelation: 'CONFLICTS'}, {assessmentId: 8, reassessmentRelation: 'ALIGNS'}, {assessmentId: 9, reassessmentRelation: null}]
  assert.deepEqual(reportReassessments(revisions, 9), [revisions[0]])
})

test('job corrections are scoped to the exact displayed job version', async () => {
  const { jobReassessments } = await import('../src/challengeDisplay.mjs')
  const items = [{jobVersionId: 9, reassessmentRelation: 'CONFLICTS'}, {jobVersionId: 8, reassessmentRelation: 'ALIGNS'}, {jobVersionId: 9, reassessmentRelation: null}]
  assert.deepEqual(jobReassessments(items, 9), [items[0]])
})

test('diagnosis corrections are scoped to the original session', async () => {
  const { diagnosisReassessments } = await import('../src/challengeDisplay.mjs')
  const items = [{diagnosisSessionId: 'a', reassessmentRelation:'CONFLICTS'}, {diagnosisSessionId:'b', reassessmentRelation:'ALIGNS'}, {diagnosisSessionId:'a', reassessmentRelation:null}]
  assert.deepEqual(diagnosisReassessments(items, 'a'), [items[0]])
})

test('reassessments identify the latest result per original statement in completion order', async () => {
  const { orderedReassessments } = await import('../src/challengeDisplay.mjs')
  const items = [
    {id: 2, parentChallengeId: 1, assessmentId: 1, reportExcerpt: 'A', reassessedAt: '2026-01-02T00:00:00Z'},
    {id: 1, assessmentId: 1, reportExcerpt: 'A', reassessedAt: '2026-01-01T00:00:00Z'},
    {id: 3, assessmentId: 1, reportExcerpt: 'A', reassessedAt: '2026-01-03T00:00:00Z'},
  ]
  assert.deepEqual(orderedReassessments(items).map(x => [x.id, x.latest]), [[3, true], [2, true], [1, false]])
})

test('finds a shared root through unassessed intermediate challenges', async () => {
  const { orderedReassessments } = await import('../src/challengeDisplay.mjs')
  const all = [
    {id: 1, parentChallengeId: null, reassessedAt: '2026-01-01T00:00:00Z'},
    {id: 2, parentChallengeId: 1, reassessedAt: null},
    {id: 3, parentChallengeId: 2, reassessedAt: null},
    {id: 4, parentChallengeId: 3, reassessedAt: '2026-01-02T00:00:00Z'},
  ]
  assert.deepEqual(orderedReassessments([all[0], all[3]], all).map(x => [x.id, x.latest]), [[4, true], [1, false]])
})
