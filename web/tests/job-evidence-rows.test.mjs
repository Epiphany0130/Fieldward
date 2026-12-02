import assert from 'node:assert/strict'
import test from 'node:test'
import { jobEvidenceRows } from '../src/jobEvidenceRows.mjs'

test('gives each cited job requirement one row with its actual evidence state', () => {
  const sql = { title: 'SQL', sourceText: '查询优化' }
  const java = { title: 'Java', sourceText: 'Java 开发' }
  const git = { title: 'Git', sourceText: '版本控制' }
  const evidence = { requirement: sql, evidenceId: 42, sourceType: 'LEARNING', sourceId: '7' }
  assert.deepEqual(jobEvidenceRows({ matched: [evidence], pending: [java], missing: [git] }), [
    { requirement: sql, label: '有通过证据', evidence },
    { requirement: java, label: '待验证' },
    { requirement: git, label: '需要练习' },
  ])
  assert.deepEqual(jobEvidenceRows({ matched: [], pending: [], missing: [] }), [])
})
