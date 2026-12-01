import test from 'node:test'
import assert from 'node:assert/strict'
import { mergeCachedAnalyses } from '../src/jobCachedAnalysis.mjs'

test('background analyses appear on refresh and obsolete snapshot results are removed', () => {
  const before = { 1: {percent: 10}, 2: {percent: 20} }
  const oldKeys = new Map([[1,'old'],[2,'same']])
  const fresh = [{job:{id:1},key:'new',personalAnalysis:{percent:80}},{job:{id:2},key:'same',personalAnalysis:null},{job:{id:3},key:'new',personalAnalysis:null}]
  const result = mergeCachedAnalyses(before,oldKeys,fresh,entry=>entry.key)
  assert.deepEqual(result,{1:{percent:80}})
  assert.deepEqual(before,{1:{percent:10},2:{percent:20}})
})

test('an old poll cannot erase a newer analysis POST result', () => {
  const afterPost = { 1: { percent: 75 } }
  const oldKeys = new Map([[1,'same']])
  const fresh = [{job:{id:1},key:'same',personalAnalysis:null}]
  assert.deepEqual(mergeCachedAnalyses(afterPost,oldKeys,fresh,e=>e.key,()=>true), afterPost)
})

test('a new result for one job does not preserve an invalidated result for another', () => {
  const previous = {1:{percent:50},2:{percent:80}}
  const keys = new Map([[1,'a'],[2,'b']])
  const fresh = [{job:{id:1},key:'a',personalAnalysis:null},{job:{id:2},key:'b',personalAnalysis:null}]
  assert.deepEqual(mergeCachedAnalyses(previous,keys,fresh,e=>e.key,id=>id===2),{2:{percent:80}})
})
