import test from 'node:test'
import assert from 'node:assert/strict'
import { createInterviewOwnerState } from '../src/interviewOwnerState.mjs'

function deferred() { let resolve, reject; const promise = new Promise((a,b)=>{ resolve=a; reject=b }); return { promise, resolve, reject } }

test('old reports and errors never overwrite a replacement session even after switching back', async () => {
  let owner = 'a'; const changes=[]
  const state=createInterviewOwnerState(() => owner, { reset:()=>changes.push('reset'), loaded:x=>changes.push(x), failed:()=>changes.push('error'), loading:x=>changes.push('loading:'+x) })
  const old=deferred(), oldRequest=state.load(() => old.promise)
  owner='b'; state.reset(); owner='a'; state.reset()
  const current=deferred(), currentRequest=state.load(() => current.promise)
  current.resolve('new'); await currentRequest
  old.resolve('old'); await oldRequest
  assert.deepEqual(changes, ['loading:true','reset','reset','loading:true','new','loading:false'])
})

test('old open completion cannot navigate, report an error, or clear new session busy state', async () => {
  let owner='a'; const changes=[]
  const state=createInterviewOwnerState(() => owner, { reset:()=>changes.push('reset'), opened:x=>changes.push(x), failed:()=>changes.push('error'), busy:x=>changes.push('busy:'+x) })
  const old=deferred(), previous=state.open(() => old.promise)
  owner='b'; state.reset()
  const current=deferred(), next=state.open(() => current.promise)
  old.reject(Error('401')); await previous
  assert.deepEqual(changes,['busy:true','reset','busy:true'])
  current.resolve('b-side'); await next
  assert.deepEqual(changes,['busy:true','reset','busy:true','b-side','busy:false'])
})
