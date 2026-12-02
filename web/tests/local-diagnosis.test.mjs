import test from 'node:test'
import assert from 'node:assert/strict'
import * as diagnosis from '../src/localDiagnosis.mjs'

test('product only exposes a configured loopback port in development', () => {
  const port = diagnosis.localDiagnosisPort
  assert.equal(port(true, 'http:', '127.0.0.1', '5179'), 5179)
  assert.equal(port(true, 'http:', 'localhost', '3456'), 3456)
  for (const input of [[false,'http:','localhost','3456'], [true,'http:','example.com','3456'], [true,'http:','localhost',undefined],
                        [true,'http:','localhost','65536'], [true,'http:','localhost','0'], [true,'http:','localhost','2e3'],
                        [true,'https:','localhost','3456'], [true,'http:','[::1]','3456']]) {
    assert.equal(port(...input), undefined)
  }
})

test('leaving before handshake cancels the intent for the same signed-in account', async () => {
  const iid = '00000000-0000-4000-8000-000000000001'
  let startRequested
  const pending = new Promise(resolve => { startRequested = resolve })
  const calls = []
  const post = async (path, body) => {
    calls.push([path, body])
    if (path.endsWith('/diagnosis-intents')) return {id:iid}
    if (path.endsWith('/start')) { startRequested(); return new Promise(() => {}) }
  }
  const flow = diagnosis.createProductDiagnosis({port:1234, getAccount:()=>'42', post,
    pcm:{connectReady:async()=>{}}, onState() {}})
  const starting = flow.start('java-backend')
  await pending
  flow.stop()
  await starting
  assert.deepEqual(calls.at(-1), [`/api/realtime/diagnosis-intents/${iid}/cancel`, {accountId:'42'}])
})

test('switch during grant acquisition cannot request media or mutate the new account', async () => {
  const id = '00000000-0000-4000-8000-000000000023'
  let owner = '88', connections = 0
  const calls = []
  const post = async path => {
    calls.push(path)
    if (path.endsWith('/diagnosis-intents')) return {id}
    if (path.endsWith('/start')) return {id, status:'ACTIVE'}
    owner = '89'
    return {token:'bound-grant'}
  }
  const flow = diagnosis.createProductDiagnosis({port:1234, getAccount:()=>owner, post,
    pcm:{connectReady:async()=>{connections++}}, onState() {}})
  await flow.start('java-backend')
  assert.equal(connections,0)
  assert.deepEqual(calls, ['/api/realtime/diagnosis-intents',`/api/realtime/diagnosis-intents/${id}/start`,`/api/realtime/${id}/grant`])
})

test('denied microphone reports an unconfirmed reservation when cancellation fails', async () => {
  const id = '00000000-0000-4000-8000-000000000041'
  const originalFetch = globalThis.fetch
  const previous = Object.getOwnPropertyDescriptor(navigator, 'mediaDevices')
  Object.defineProperty(navigator,'mediaDevices',{configurable:true, value:{
    async getUserMedia() { throw Error('permission denied') }
  }})
  globalThis.fetch = async path => {
    if (path.endsWith('/csrf')) return Response.json({headerName:'X-CSRF-TOKEN',token:'csrf'})
    if (path.endsWith('/diagnosis-intents')) return Response.json({id})
    if (path.endsWith('/start')) return Response.json({id,status:'ACTIVE'})
    if (path.endsWith('/grant')) return Response.json({token:'grant'})
    return new Response(null, {status:409})
  }
  try {
    const states = []
    const flow = diagnosis.browserDiagnosis({port:1234,getAccount:()=>'100',verifyAccount:async()=>'100',onState:text=>states.push(text)})
    await flow.start('java-backend')
    flow.dispose()
    assert.match(states.at(-2),/预留状态未确认/)
  } finally {
    globalThis.fetch = originalFetch
    if (previous) Object.defineProperty(navigator,'mediaDevices',previous)
    else delete navigator.mediaDevices
  }
})

test('authoritative retry can proceed after a previously unconfirmed reservation', async () => {
  const id = '00000000-0000-4000-8000-000000000038'
  let failing = true
  const post = async path => {
    if (path.endsWith('/diagnosis-intents')) return {id}
    if (path.endsWith('/start')) return {id,status:'ACTIVE'}
    if (failing) throw Error('offline')
    return {token:'fresh'}
  }
  const states = []
  const flow = diagnosis.createProductDiagnosis({port:1234,getAccount:()=>'1234', post,
    pcm:{connectReady:async()=>{}},onState:text=>states.push(text)})
  await flow.start('java-backend')
  assert.match(states.at(-1),/未确认/)
  failing = false
  await flow.start('java-backend')
  assert.equal(states.at(-1),'已连接')
  flow.stop()
})

test('server reservation conflict shows the reason on the product page', async () => {
  const { javaHttp } = await import('../../realtime-service/browser-test/java-http.js')
  const id = '00000000-0000-4000-8000-000000000099'
  const {post} = javaHttp(async path => {
    if (path.endsWith('/csrf')) return Response.json({headerName:'X-CSRF',token:'t'})
    if (path.endsWith('/diagnosis-intents')) return Response.json({id})
    if (path.endsWith('/start')) return Response.json({code:'DIAGNOSIS_RESERVATION_HELD'},{status:409})
    return new Response(null,{status:204})
  })
  const states = []
  const flow = diagnosis.createProductDiagnosis({port:1234,getAccount:()=>'345',post,
    pcm:{connectReady(){}},onState:text=>states.push(text)})
  await flow.start('java-backend')
  assert.match(states.at(-1),/仍有积分预留/)
})

test('fixture setup failure directs the student to the required project and service', async () => {
  const states = []
  const flow = diagnosis.createProductDiagnosis({port:1234, fixtureOnly:true, getAccount:()=>'345',
    post:async()=>{throw Error('offline')}, pcm:{connectReady(){}}, onState:message=>states.push(message)})
  await flow.start('java-backend')
  assert.match(states.at(-1),/示例项目/)
  assert.doesNotMatch(states.at(-1),/麦克风/)
})
