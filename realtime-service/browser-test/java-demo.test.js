import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createDiagnosisDemo } from './java-demo.js'

test('account switch aborts active diagnosis and suppresses stale success', async () => {
  let signal, resolve, stopped=0
  const states=[]
  const demo=createDiagnosisDemo({start:options=>{signal=options.signal;return new Promise(r=>{resolve=r})},onStatus:s=>states.push(s)})
  const pending=demo.start({accountId:'1'})
  demo.setAccount('2')
  assert.equal(signal.aborted,true)
  resolve({stop(){stopped++}})
  await pending
  assert.equal(stopped,1)
  assert.notEqual(states.at(-1),'已连接')
})

test('failure is visible and retry succeeds without exposing error contents', async () => {
  const states=[]; let calls=0
  const demo=createDiagnosisDemo({start:async()=>{if (++calls===1) throw Error('secret');return {stop(){}}},onStatus:s=>states.push(s)})
  await demo.start({accountId:'1'})
  assert.equal(states.at(-1),'连接失败，请重试。')
  await demo.start({accountId:'1'})
  assert.equal(states.at(-1),'已连接')
  demo.stop()
  assert.equal(states.at(-1),'已断开')
})

test('unconfirmed reservation blocks same account retries even after account switching', async () => {
  const states=[]; let calls=0
  const demo=createDiagnosisDemo({start:async()=>{calls++;const e=Error('unknown');e.compensation='unconfirmed';throw e},onStatus:s=>states.push(s)})
  await demo.start({accountId:'1'})
  assert.match(states.at(-1),/预留.*未确认/)
  await demo.start({accountId:'1'})
  assert.equal(calls,1)
  demo.setAccount('2')
  await demo.start({accountId:'2'})
  assert.equal(calls,2)
  demo.setAccount('1')
  await demo.start({accountId:'1'})
  assert.equal(calls,2)
})

test('a cancelled in-flight start blocks retries until its outcome is known', async () => {
  let rejectStart,calls=0
  const demo=createDiagnosisDemo({start:()=>{calls++;return new Promise((_,reject)=>{rejectStart=reject})},onStatus:()=>{}})
  const first=demo.start({accountId:'1'})
  demo.stop()
  await demo.start({accountId:'1'})
  assert.equal(calls,1)
  const e=Error('unknown');e.compensation='unconfirmed';rejectStart(e)
  await first
  await demo.start({accountId:'1'})
  assert.equal(calls,1)
})
