import test from 'node:test'
import assert from 'node:assert/strict'
import { initialInterviewSelection, canStartInterview } from '../src/interviewSetup.mjs'

test('a selected job and newest resume are preserved when the job is available', () => {
  const result=initialInterviewSelection({jobVersion:'31'},[{version:2},{version:5}],[{id:'java',title:'Java'}],[{job:{title:'Java 实习'},match:{jobVersion:31}}],null)
  assert.deepEqual(result,{resumeVersion:5,kind:'job',jobVersion:31,directionId:'',unavailable:false})
})
test('a stale job cannot silently become a direction interview', () => {
  const result=initialInterviewSelection({jobVersion:'31'},[{version:2}],[{id:'java',title:'Java'}],[], 'java')
  assert.equal(result.kind,'job'); assert.equal(result.unavailable,true); assert.equal(result.jobVersion,undefined)
})
test('even valid selections cannot start while transport is disabled', () => {
  assert.equal(canStartInterview({resumeVersion:1,kind:'direction',directionId:'java'},false),false)
  assert.equal(canStartInterview({resumeVersion:1,kind:'direction',directionId:'java'},true),true)
  assert.equal(canStartInterview({resumeVersion:1,kind:'job',jobVersion:undefined},true),false)
})

test('changing the deep link reloads the interview target', async () => {
  const { reactive, nextTick } = await import('vue')
  const { watchInterviewTarget } = await import('../src/interviewSetup.mjs')
  const query = reactive({ jobVersion: '31' })
  let loads = 0
  const stop = watchInterviewTarget(() => [query.jobVersion, query.directionId], () => loads++)
  query.jobVersion = '32'
  await nextTick()
  assert.equal(loads, 1)
  stop()
})
