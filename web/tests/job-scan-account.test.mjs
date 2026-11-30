import test from 'node:test'
import assert from 'node:assert/strict'
import { scanForOwner } from '../src/jobScan.mjs'
test('stops before next paid request when account changes during a request', async () => {
  let owner='1', release
  const gate=new Promise(resolve => { release=resolve })
  const calls=[]
  const task=scanForOwner(['a','b'], '1', () => owner, async (item, expected) => { calls.push([item,expected]); await gate })
  owner='2'; release(); await task
  assert.deepEqual(calls,[['a','1']])
})
