import test from 'node:test'
import assert from 'node:assert/strict'
import { questionPlayback } from '../src/questionPlayback.mjs'

function fixture(voices = []) {
  const engine = Object.assign(new EventTarget(), {
    getVoices:() => voices, cancel(){}, speak(utterance){engine.utterance=utterance}
  })
  let requests=0, plays=0
  const player={src:'',pause(){},removeAttribute(){this.src=''},load(){},async play(){plays++}}
  const statuses=[]
  const options={engine,utterance:text=>({text}),player,
    load:async()=>{requests++;return new Blob(['wav'])},status:message=>statuses.push(message)}
  return {engine,options,requests:()=>requests,plays:()=>plays,statuses}
}

test('voice discovery selects newly loaded local Chinese and avoids host synthesis', async () => {
  const voices=[]
  const f=fixture(voices), playback=questionPlayback(f.options)
  const speaking=playback.speak('怎么验证？')
  voices.push({lang:'zh-CN',localService:true})
  f.engine.dispatchEvent(new Event('voiceschanged'))
  await speaking
  assert.equal(f.engine.utterance.voice,voices[0])
  f.engine.utterance.onstart()
  assert.equal(f.requests(),0)
  playback.stop()
})
test('native synthesis failure switches to WAV and retries cached playback', async () => {
  const f=fixture([{lang:'zh-CN',localService:true}]), playback=questionPlayback(f.options)
  await playback.speak('怎么验证？')
  await f.engine.utterance.onerror()
  assert.equal(f.plays(),1)
  assert.equal(f.requests(),1)
  await playback.speak('怎么验证？')
  assert.equal(f.plays(),2)
  assert.equal(f.requests(),1)
  playback.stop()
})
test('stopping before the host reply prevents late playback', async () => {
  const f=fixture()
  let resolveAudio, started
  const began=new Promise(resolve=>{started=resolve})
  const playback=questionPlayback({...f.options,engine:undefined,load:()=>{started();return new Promise(resolve=>{resolveAudio=resolve})}})
  const pending=playback.speak('怎么验证？')
  await began
  playback.stop()
  resolveAudio(new Blob(['wav']))
  await pending
  assert.equal(f.plays(),0)
  assert.equal(f.options.player.src,'')
})
test('a browser that ends synthesis before starting speech uses host audio', async () => {
  const f=fixture([{lang:'zh-CN',localService:true}]), playback=questionPlayback(f.options)
  await playback.speak('说说你的思路。')
  await f.engine.utterance.onend()
  assert.equal(f.plays(),1)
  playback.stop()
})

test('long lectures advance by sentence within the host limit and changing turns cancels pending audio', async () => {
  const f=fixture()
  const a='甲'.repeat(295)+'。', b='乙'.repeat(310)+'？', c='😀'.repeat(260)+'！'
  const chunks=[], signals=[]
  let pending
  const playback=questionPlayback({...f.options,engine:undefined,load:async(part,signal)=>{
    chunks.push(part); signals.push(signal)
    if(part===b) return new Promise(resolve=>{pending=resolve})
    return new Blob(['wav'])
  }})
  await playback.speak(a+b+c)
  assert.deepEqual(chunks,[a])
  const ending=f.options.player.onended()
  assert.deepEqual(chunks,[a,b])
  await playback.speak('新问题？')
  assert.equal(signals[1].aborted,true)
  pending(new Blob(['stale']))
  await ending
  assert.equal(f.plays(),2)
  await playback.speak(c)
  await f.options.player.onended()
  const parts=chunks.slice(3)
  assert.equal(parts.join(''),c)
  assert.ok(parts.every(part=>part.length<=500 && part.isWellFormed()))
  playback.stop()
})
