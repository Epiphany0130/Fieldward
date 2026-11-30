import { test } from 'node:test'
import assert from 'node:assert/strict'
import { submitProgressSelection } from '../src/applicationProgressSelection.mjs'

test('pending or failed progress changes keep the previously saved selection', async () => {
  const select = { value: 'INTERVIEW' }
  let submitted
  let reject
  const pending = submitProgressSelection(select, 'APPLIED', value => {
    submitted = value
    return new Promise((_, fail) => { reject = fail })
  })
  assert.equal(submitted, 'INTERVIEW')
  assert.equal(select.value, 'APPLIED')
  reject(new Error('offline'))
  await assert.rejects(pending, /offline/)
  assert.equal(select.value, 'APPLIED')
})

test('empty selection restores saved progress without sending a write', async () => {
  const select = { value: '' }
  await submitProgressSelection(select, 'APPLIED', () => { throw new Error('unexpected write') })
  assert.equal(select.value, 'APPLIED')
})
