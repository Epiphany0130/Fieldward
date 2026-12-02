import { test } from 'node:test'
import assert from 'node:assert/strict'
import { javaHttp } from './java-http.js'
import { startDiagnosis } from './java-diagnosis.js'

test('sends same-origin CSRF protected Java requests and parses responses', async () => {
  const calls=[]
  const fetcher=async (url, options) => { calls.push([url, options]); return new Response(JSON.stringify(url === '/api/auth/csrf' ? {headerName:'X-CSRF-TOKEN',token:'token'} : {id:'abc'}), {status:200}) }
  const {post,get}=javaHttp(fetcher)
  assert.deepEqual(await post('/api/realtime',{accountId:'42'}),{id:'abc'})
  assert.equal(calls[0][0],'/api/auth/csrf')
  assert.equal(calls[1][1].headers.get('X-CSRF-TOKEN'),'token')
  assert.equal(calls[1][1].credentials,'same-origin')
  assert.equal(calls[0][1].redirect,'error')
  assert.equal(calls[1][1].redirect,'error')
  assert.deepEqual(JSON.parse(calls[1][1].body),{accountId:'42'})
  await get('/api/realtime/diagnosis-by-request?accountId=42&requestId=x')
  assert.equal(calls[2][1].method,'GET')
})

test('rejects non-realtime destinations and Java failures', async () => {
  let calls=0
  const client=javaHttp(async()=>{calls++;return new Response('{}',{status:403})})
  await assert.rejects(client.get('https://example.com/api/realtime'))
  assert.equal(calls,0)
  await assert.rejects(client.post('/api/realtime',{}))
  assert.equal(calls,1)
})

test('intent cancellation accepts successful empty response',async()=>{
 const client=javaHttp(async url=>url==='/api/auth/csrf'?new Response(JSON.stringify({headerName:'X-CSRF',token:'t'}),{status:200}):new Response(null,{status:200}))
 await client.post('/api/realtime/diagnosis-intents/00000000-0000-4000-8000-000000000001/cancel',{accountId:'42'})
})

test('Java adapter hands a started session and grant to PCM handshake', async () => {
  const calls=[]; const id='00000000-0000-4000-8000-000000000001'
  const fetcher=async (url,options)=>{
    calls.push([url,options.method])
    const body=url==='/api/auth/csrf'?{headerName:'X-CSRF-TOKEN',token:'t'}:
      url==='/api/realtime'?{id,status:'ACTIVE'}:{token:'grant'}
    return new Response(JSON.stringify(body),{status:200})
  }
  let handshake
  const pcm={generation:1,connectReady:async args=>{handshake=args},stop(){}}
  const result=await startDiagnosis({...javaHttp(fetcher),pcm,accountId:'42',directionId:'java',requestId:'r',port:1234,isCurrent:()=>true})
  assert.equal(result.sessionId,id)
  assert.equal(handshake.grant,'grant')
  assert.deepEqual(calls.map(x=>x[0]),['/api/auth/csrf','/api/realtime','/api/auth/csrf',`/api/realtime/${id}/grant`])
  result.stop()
})

test('hanging compensation is bounded and reported as unconfirmed', async () => {
  const id = '00000000-0000-4000-8000-000000000001'
  const {post} = javaHttp(async (path, options) => {
    if (path.endsWith('/csrf')) return Response.json({headerName:'X-CSRF',token:'t'})
    if (path.endsWith('/diagnosis-intents')) return Response.json({id})
    if (path.endsWith('/start')) return Response.json({id,status:'ACTIVE'})
    if (path.endsWith('/grant')) return new Response(null,{status:409})
    return new Promise((_, reject) => options.signal?.addEventListener('abort', () => reject(Error('timeout'))))
  }, 20)
  const {startIntentDiagnosis} = await import('./java-diagnosis.js')
  const started = startIntentDiagnosis({post,pcm:{connectReady(){}},accountId:'42',directionId:'java',port:1234,isCurrent:()=>true})
  const timeout = new Promise((_, reject) => setTimeout(() => reject(Error('hung compensation')), 150))
  await assert.rejects(Promise.race([started, timeout]), error => error.compensation === 'unconfirmed')
})
