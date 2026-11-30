import assert from 'node:assert/strict'

export function validateRun({sent, received, cleanup}) {
  const starts=sent.filter(x=>x.type==='pcm_start')
  assert.equal(starts.length,2,'two capture turns started')
  for (const start of starts) assert.deepEqual([start.encoding,start.sample_rate,start.channels],['pcm_s16le',16000,1])
  const chunks=sent.filter(x=>x.type==='pcm_chunk').map(x=>Buffer.from(x.data,'base64'))
  assert.ok(chunks.length && chunks.every(x=>x.length===8192),'expected PCM chunks')
  const pcm=Buffer.concat(chunks); let crossings=0
  for(let i=2;i<pcm.length;i+=2) if(pcm.readInt16LE(i-2)<=0 && pcm.readInt16LE(i)>0) crossings++
  const frequency=crossings*16000/(pcm.length/2)
  assert.ok(frequency>400 && frequency<480,`synthetic frequency ${frequency} Hz`)
  for(const type of ['opened','audio_chunk','turn_complete','interrupted']) assert.ok(received.some(x=>x.type===type),`missing ${type}`)
  for(const type of ['pcm_end','interrupt','close']) assert.ok(sent.some(x=>x.type===type),`missing ${type}`)
  assert.ok(cleanup.tracks.length && cleanup.tracks.every(x=>x==='ended'))
  assert.ok(cleanup.contexts.length && cleanup.contexts.every(x=>x.state==='closed' && x.rate===16000))
  assert.equal(cleanup.syntheticState,'closed')
  return frequency
}

export async function terminate(child, timeout=2000) {
  if (!child || child.exitCode !== null || child.signalCode !== null || child.pid === undefined) return
  await new Promise(resolve => {
    let timer
    const done=()=>{clearTimeout(timer);child.removeListener('exit',done);resolve()}
    child.once('exit',done)
    timer=setTimeout(()=>{
      child.kill('SIGKILL')
      timer=setTimeout(done,timeout)
      if (child.exitCode !== null || child.signalCode !== null) done()
    },timeout)
    child.kill()
    if (child.exitCode !== null || child.signalCode !== null) done()
  })
}
