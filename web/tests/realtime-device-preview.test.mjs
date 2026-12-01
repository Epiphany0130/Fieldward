import test from 'node:test'
import assert from 'node:assert/strict'
import { createDevicePreview } from '../src/realtimeDevicePreview.mjs'

function deferred() { let resolve, reject; const promise = new Promise((a, b) => { resolve = a; reject = b }); return { promise, resolve, reject } }
function stream() { let stopped = 0; return { getTracks: () => [{ stop: () => stopped++ }], get stopped() { return stopped } } }
function setup() {
  const requests = [], states = [], previews = []
  const controller = createDevicePreview({ request: constraints => { const pending = deferred(); requests.push({ ...pending, constraints }); return pending.promise }, state: value => states.push(value), preview: value => previews.push(value) })
  return { controller, requests, states, previews }
}
test('switching mode stops tracks and resets misleading permission status', async () => {
  const { controller, requests, states, previews } = setup()
  const pending = controller.check('VIDEO'), video = stream()
  requests[0].resolve(video); await pending
  assert.deepEqual(requests[0].constraints, { audio: true, video: true })
  controller.stop()
  assert.equal(video.stopped, 1)
  assert.equal(previews.at(-1), null)
  assert.deepEqual(states.at(-1), { busy: false, status: '请选择电话或视频，检查设备权限。' })
})
test('stopped pending permission can retry; stale completion never alters current state', async () => {
  const { controller, requests, states, previews } = setup()
  const old = controller.check('VIDEO')
  controller.stop()
  const current = controller.check('PHONE')
  const oldStream = stream(); requests[0].resolve(oldStream); await old
  assert.equal(oldStream.stopped, 1)
  assert.equal(states.at(-1).busy, true)
  assert.deepEqual(requests[1].constraints, { audio: true, video: false })
  const newStream = stream(); requests[1].resolve(newStream); await current
  assert.equal(previews.at(-1), newStream)
  assert.deepEqual(states.at(-1), { busy: false, status: '麦克风已授权。' })
  controller.dispose(); assert.equal(newStream.stopped, 1)
})
test('unmount discards a late permission response without updating the view', async () => {
  const { controller, requests, states, previews } = setup()
  const pending = controller.check('VIDEO'); controller.dispose()
  const oldStates = states.length, oldPreviews = previews.length, late = stream()
  requests[0].resolve(late); await pending
  assert.equal(late.stopped, 1)
  assert.equal(states.length, oldStates); assert.equal(previews.length, oldPreviews)
})
