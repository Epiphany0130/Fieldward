import assert from 'node:assert/strict'
import {test} from 'node:test'
import {PcmClient} from './pcm-client.js'

test('learning preview keeps video local and closes tracks on stop',async()=>{
  const tracks=[{kind:'audio',stop(){this.ended=true}},{kind:'video',stop(){this.ended=true}}]
  const stream={getTracks:()=>tracks,getVideoTracks:()=>[tracks[1]]}
  const sent=[]
  const socket={readyState:1,send:data=>sent.push(JSON.parse(data)),close(){}}
  let preview
  const client=new PcmClient({getMedia:async()=>stream,makeSocket:()=>socket,
    previewVideo:value=>{preview=value},onStatus(){}})
  await client.connect({port:12345,account:1,session:'s',grant:'g',mode:'VIDEO'})
  assert.equal(preview,stream)
  socket.onopen()
  assert.deepEqual(sent,[{type:'open',account_id:1,session_id:'s',grant:'g',mode:'VIDEO'}])
  assert.ok(!tracks[1].ended)
  client.stop()
  assert.equal(preview,null)
  assert.ok(tracks.every(track=>track.ended))
})
