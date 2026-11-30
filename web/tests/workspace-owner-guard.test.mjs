import test from 'node:test'
import assert from 'node:assert/strict'
import { createWorkspaceOwnerGuard } from '../src/workspaceOwnerGuard.mjs'

function deferred() { let resolve, reject; const promise = new Promise((a,b) => { resolve=a; reject=b }); return {promise, resolve, reject} }

test('stale account side creation cannot update, navigate, or expire the new session', async () => {
  let owner = 'a'
  const guard = createWorkspaceOwnerGuard(() => owner)
  const calls = []
  async function create(request) {
    const token = guard.begin()
    try {
      const result = await request.promise
      if (guard.current(token)) calls.push('add:'+result, 'navigate:'+result)
    } catch {
      if (guard.current(token)) calls.push('expire')
    }
  }
  const success = deferred(), failure = deferred()
  const first = create(success), second = create(failure)
  owner='b'; guard.invalidate()
  success.resolve('a-side'); failure.reject(new Error('401'))
  await Promise.all([first,second])
  assert.deepEqual(calls, [])
  const valid = deferred(), third = create(valid)
  valid.resolve('b-side'); await third
  assert.deepEqual(calls, ['add:b-side','navigate:b-side'])
})

test('overlapping loads and switching away and back invalidate stale results', () => {
  let owner='a'; const guard=createWorkspaceOwnerGuard(() => owner)
  const first=guard.beginLoad(), next=guard.beginLoad()
  assert.equal(guard.current(first), false)
  assert.equal(guard.current(next), true)
  owner='b'; guard.invalidate(); owner='a'; guard.invalidate()
  assert.equal(guard.current(next), false)
  assert.equal(guard.current(guard.beginLoad()), true)
})

test('a chat child cannot expire a replacement session even when the same user returns', () => {
  let owner='a'; const guard=createWorkspaceOwnerGuard(() => owner)
  const expired=[]
  const child=guard.guardChild(() => expired.push('expired'))
  owner='b'; guard.invalidate(); child()
  owner='a'; guard.invalidate(); child()
  assert.deepEqual(expired, [])
  const currentChild=guard.guardChild(() => expired.push('expired'))
  currentChild()
  assert.deepEqual(expired, ['expired'])
})
