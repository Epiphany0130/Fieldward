import {test} from 'node:test'
import assert from 'node:assert/strict'
import {startIntentDiagnosis} from './java-diagnosis.js'
const iid='00000000-0000-4000-8000-000000000001', sid='00000000-0000-4000-8000-000000000002'
const opts={accountId:'42',directionId:'java-backend',port:1234,isCurrent:()=>true,pcm:{generation:1,connectReady:async()=>{},stop(){}}}
test('issues intent before starting and then performs actual handshake',async()=>{
 const calls=[]; const post=async(path,body)=>{calls.push([path,body]); if(path.endsWith('/diagnosis-intents'))return{id:iid}; if(path.endsWith('/start'))return{id:sid,status:'ACTIVE'}; return{token:'g'}}
 const result=await startIntentDiagnosis({...opts,post}); assert.equal(result.sessionId,sid)
 assert.deepEqual(calls.map(c=>c[0]),['/api/realtime/diagnosis-intents',`/api/realtime/diagnosis-intents/${iid}/start`,`/api/realtime/${sid}/grant`]); result.stop()
})
test('abort during pending start immediately cancels intent without waiting for start response',async()=>{
 const calls=[]; let rejectStart; const signal=new AbortController()
 const post=(path,body)=>{calls.push([path,body]); if(path.endsWith('/diagnosis-intents'))return Promise.resolve({id:iid}); if(path.endsWith('/start'))return new Promise((_,reject)=>{rejectStart=reject}); return Promise.resolve(undefined)}
 const pending=startIntentDiagnosis({...opts,post,signal:signal.signal}); const rejected=assert.rejects(pending,e=>e.compensation==='confirmed'); await new Promise(r=>setTimeout(r,0)); signal.abort(); await new Promise(r=>setTimeout(r,0))
 assert.equal(calls.at(-1)[0],`/api/realtime/diagnosis-intents/${iid}/cancel`); rejectStart(Error('late'))
 await rejected
})
test('cancelled start resolves even if its original HTTP request never returns',async()=>{
 const signal=new AbortController();let cancellation=false
 const post=path=>path.endsWith('/diagnosis-intents')?Promise.resolve({id:iid}):path.endsWith('/start')?new Promise(()=>{}):(cancellation=true,Promise.resolve())
 const pending=startIntentDiagnosis({...opts,post,signal:signal.signal});await new Promise(r=>setTimeout(r,0));signal.abort()
 await assert.rejects(Promise.race([pending,new Promise((_,reject)=>setTimeout(()=>reject(Error('hung')),100))]),e=>e.compensation==='confirmed')
 assert.equal(cancellation,true)
})
test('account change during start never compensates against a different login',async()=>{
 let current=true;const calls=[]
 const post=async(path)=>{calls.push(path);if(path.endsWith('/diagnosis-intents'))return{id:iid};current=false;throw Error('lost')}
 await assert.rejects(startIntentDiagnosis({...opts,post,isCurrent:()=>current}),e=>e.compensation==='unconfirmed')
 assert.equal(calls.length,2)
})
test('unknown provider cost is never claimed as refunded',async()=>{
 const post=async(path)=>{if(path.endsWith('/diagnosis-intents'))return{id:iid};if(path.endsWith('/start'))return{id:sid,status:'ACTIVE'};if(path.endsWith('/grant'))throw Error('lost');throw Error('started provider')}
 await assert.rejects(startIntentDiagnosis({...opts,post}),e=>e.compensation==='unconfirmed')
})
test('superseded pending start is cancelled and cannot replace a newer connection',async()=>{
 let next=0;const i2='00000000-0000-4000-8000-000000000003', calls=[];const pcm={generation:0,connectReady:async function(){this.generation++},stop(){this.generation++}}
 const post=path=>{calls.push(path);if(path.endsWith('/diagnosis-intents'))return Promise.resolve({id:++next===1?iid:i2});if(path===`/api/realtime/diagnosis-intents/${iid}/start`)return new Promise(()=>{});if(path.endsWith('/start'))return Promise.resolve({id:sid,status:'ACTIVE'});if(path.endsWith('/cancel'))return Promise.resolve();return Promise.resolve({token:'g'})}
 const first=startIntentDiagnosis({...opts,pcm,post});const rejected=assert.rejects(first,e=>e.compensation==='confirmed');await new Promise(r=>setTimeout(r,0))
 const second=await startIntentDiagnosis({...opts,pcm,post});await rejected;assert.equal(calls.includes(`/api/realtime/diagnosis-intents/${iid}/cancel`),true);second.stop()
})

test('the selected video mode binds the direction session and camera handshake', async () => {
  const modes = []
  const post = async (path, body) => {
    if (path.endsWith('/diagnosis-intents')) return {id:iid}
    if (path.endsWith('/start')) { modes.push(body.mode); return {id:sid, status:'ACTIVE'} }
    return {token:'g'}
  }
  const pcm = {connectReady: async options => modes.push(options.mode)}
  const result = await startIntentDiagnosis({...opts, mode:'VIDEO', post, pcm})
  assert.deepEqual(modes, ['VIDEO','VIDEO'])
  result.stop()
})
