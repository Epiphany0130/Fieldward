import test from 'node:test'
import assert from 'node:assert/strict'
import { classifyFraming } from '../public/pose/framing.mjs'
import { assessSnapshot } from '../src/poseSnapshot.mjs'

const point = (x, y, visibility=0.95) => ({x,y,visibility})
const pose = (left=point(.25,.5),right=point(.75,.5),head=point(.5,.2)) => {
  const landmarks = []
  landmarks[0]=head
  landmarks[11]=left
  landmarks[12]=right
  return landmarks
}
test('only a single visible head and two reliable shoulders can give a framing recommendation', () => {
  assert.equal(classifyFraming([pose()],640,480),'FRAMED')
  assert.equal(classifyFraming([pose(point(.02,.5))],640,480),'EDGE')
  assert.equal(classifyFraming([pose(point(.25,.3),point(.75,.65))],640,480),'TILTED')
  assert.equal(classifyFraming([pose(point(.25,.4),point(.75,.56))],1280,480),'FRAMED')
  for (const people of [[],[pose(),pose()],[pose(point(.25,.5,.1))],[pose(undefined,undefined,point(.5,.2,.3))],[pose(point(NaN,.5))],[pose(point(.49,.5),point(.51,.5))]]) {
    assert.equal(classifyFraming(people,640,480),'UNASSESSED')
  }
})
test('worker failure, startup failure and cancel all close the snapshot and release resources', async () => {
  for (const action of ['fail','cancel','startup','timeout','success']) {
    let closed=0,terminated=0
    const bitmap={close(){closed++}}, stop=new AbortController()
    const worker={terminate(){terminated++},postMessage() {
      if(action==='fail') queueMicrotask(()=>this.onerror({}))
      if(action==='success') queueMicrotask(()=>this.onmessage({data:'FRAMED'}))
      if(action==='cancel') queueMicrotask(()=>stop.abort())
    }}
    const result=await assessSnapshot(bitmap,stop.signal,()=>{if(action==='startup') throw Error(); return worker},20)
    assert.equal(result,action==='success'?'FRAMED':'UNASSESSED')
    assert.equal(closed,1)
    assert.equal(terminated,action==='startup'?0:1)
  }
})

test('self-hosted model and unchanged runtime files match the fixed release', async () => {
  const {readFile}=await import('node:fs/promises')
  const {createHash}=await import('node:crypto')
  const hashes={
    'pose_landmarker_lite.task':'59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a',
    'vision_bundle.mjs':'40f4123dfcd75cfa58add046919cc6f52fde66f009ff582997c09ba54c6ba27c',
    'vision_wasm_nosimd_internal.js':'927def7b465c51b86e4b3060f93646aca4e27121f4b8fc0483786e407ea9cf1f',
    'vision_wasm_nosimd_internal.wasm':'3821ea9b1f7fb8c549ef2a064ef5c85750bf375c545a49fd6eea0df44a95f1f4'
  }
  for (const [file,hash] of Object.entries(hashes)) {
    const bytes=await readFile(new URL('../public/pose/vendor/'+file,import.meta.url))
    assert.equal(createHash('sha256').update(bytes).digest('hex'),hash,file)
  }
})
