import test from 'node:test'
import assert from 'node:assert/strict'
import { createResumeDraftOwner } from '../src/resumeDraftOwner.mjs'
function deferred() { let resolve, reject; const promise = new Promise((a,b)=>{resolve=a;reject=b}); return {promise, resolve, reject} }

test('an old save response cannot start submit or alter the new account after account switch', async () => {
  let owner='a'; const guard=createResumeDraftOwner(()=>owner), wait=deferred(), events=[]
  const run=guard.write({ save:()=>wait.promise, onSaved:()=>events.push('save'), submit:()=>{events.push('submit');return Promise.resolve('done')}, onSubmitted:()=>events.push('done'), onError:()=>events.push('error'), onFinally:()=>events.push('finally') })
  owner='b'; guard.invalidate(); wait.resolve('saved'); await run
  assert.deepEqual(events,[])
})

test('old load failures and same-owner replacement are ignored; current write completes', async () => {
  let owner='a'; const guard=createResumeDraftOwner(()=>owner), pending=deferred(), events=[]
  const run=guard.load(()=>pending.promise,()=>events.push('loaded'),()=>events.push('error'),()=>events.push('finally'))
  owner='b'; guard.invalidate(); owner='a'; guard.invalidate(); pending.reject(new Error('401')); await run
  assert.deepEqual(events,[])
  await guard.write({save:async()=>1,onSaved:()=>events.push('saved'),submit:async()=>2,onSubmitted:()=>events.push('submitted'),onError:()=>events.push('error'),onFinally:()=>events.push('finally')})
  assert.deepEqual(events,['saved','submitted','finally'])
})
