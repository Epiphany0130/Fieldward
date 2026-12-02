// Local experiments only. Java and Python production realtime remain disabled.
const owners = new WeakMap()
// The creation intent is issued by Java; cancel is serialized with start on the server.
export async function startIntentDiagnosis({post,pcm,accountId,directionId,port,isCurrent,signal,mode='PHONE',resumeSessionId}) {
  const account=Number(accountId)
  if(!['PHONE','VIDEO'].includes(mode)||typeof accountId!=='string'||!/^[1-9]\d*$/.test(accountId)||!Number.isSafeInteger(account)||typeof directionId!=='string'||!directionId.trim()||!Number.isInteger(port)||port<1||port>65535||typeof post!=='function'||typeof pcm?.connectReady!=='function'||typeof isCurrent!=='function') throw Error('invalid diagnosis request')
  if(signal?.aborted||!isCurrent()) throw Error('diagnosis connection cancelled')
  owners.get(pcm)?.stop?.()
  const owner={accountId}; owners.set(pcm,owner)
  let intent,sessionId,started=false,connected=false,connectionGeneration,cancelPromise
  let wake; const interrupted=new Promise(resolve=>{wake=()=>resolve(interruptedMarker)}),interruptedMarker=Symbol('interrupted')
  const wait=async pending=>{const value=await Promise.race([pending,interrupted]);if(value===interruptedMarker)throw Error('cancelled');return value}
  const validId=value=>typeof value==='string'&&/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)
  if (resumeSessionId !== undefined && !validId(resumeSessionId)) throw Error('invalid resume session')
  const cancelled=()=>signal?.aborted||!isCurrent()||owners.get(pcm)!==owner
  const stop=()=>{signal?.removeEventListener('abort',onAbort);wake();if(owners.get(pcm)===owner&&connectionGeneration!==undefined&&pcm.generation===connectionGeneration)pcm.stop?.();if(started&&!connected)void cancel()}
  const cancel=()=>{
    if(!intent||!isCurrent())return Promise.resolve(false)
    if(!cancelPromise)cancelPromise=Promise.resolve().then(()=>{if(!isCurrent())throw Error('account changed');return post(`/api/realtime/diagnosis-intents/${intent}/cancel`,{accountId})}).then(()=>true,()=>false)
    return cancelPromise
  }
  const onAbort=()=>{stop();void cancel()}
  owner.stop=stop;signal?.addEventListener('abort',onAbort,{once:true})
  try {
    const issued=await wait(post('/api/realtime/diagnosis-intents',{accountId}))
    if(!validId(issued?.id))throw Error('intent unavailable')
    intent=issued.id
    if(cancelled())throw Error('cancelled')
    started=true
    const path = resumeSessionId ? `/api/realtime/diagnosis-intents/${intent}/resume` : `/api/realtime/diagnosis-intents/${intent}/start`
    const session=await wait(post(path,{accountId,directionId,mode,...(resumeSessionId && {sessionId:resumeSessionId})}))
    if(validId(session?.id))sessionId=session.id
    if(cancelled()||!sessionId||(resumeSessionId && sessionId!==resumeSessionId)||session.status!=='ACTIVE')throw Error('session unavailable')
    const grant=await wait(post(`/api/realtime/${sessionId}/grant`))
    if(cancelled()||typeof grant?.token!=='string'||!grant.token)throw Error('grant unavailable')
    const ready=pcm.connectReady({port,account,session:sessionId,grant:grant.token,mode});connectionGeneration=pcm.generation
    await wait(ready);if(cancelled())throw Error('cancelled')
    connected=true;return {sessionId,stop}
  } catch (cause) {
    stop();const safe=!started||await cancel()
    const error=new Error('diagnosis connection failed');error.compensation=safe?'confirmed':'unconfirmed';error.sessionId=sessionId
    if(cause?.code==='DIAGNOSIS_RESERVATION_HELD')error.code=cause.code
    throw error
  } finally {if(!connected)signal?.removeEventListener('abort',onAbort)}
}
export async function startDiagnosis({ post, get, pcm, accountId, directionId, requestId, port, isCurrent, signal }) {
  const account = Number(accountId)
  if (typeof accountId !== 'string' || !/^[1-9]\d*$/.test(accountId) || !Number.isSafeInteger(account) ||
      typeof directionId !== 'string' || !directionId.trim() || typeof requestId !== 'string' || !requestId.trim() ||
      !Number.isInteger(port) || port < 1 || port > 65535 || typeof post !== 'function' ||
      typeof pcm?.connectReady !== 'function' || typeof isCurrent !== 'function') throw Error('invalid diagnosis request')
  if (signal?.aborted || !isCurrent()) throw Error('diagnosis connection cancelled')
  owners.get(pcm)?.stop?.()
  const owner = { accountId, requestId }
  owners.set(pcm, owner)
  let sessionId
  let startAttempted = false
  const startBody = { purpose: 'DIAGNOSIS', mode: 'PHONE', accountId, directionId, requestId }
  const validId = value => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)
  const cancelled = () => signal?.aborted || !isCurrent() || owners.get(pcm) !== owner
  let connected = false
  let connectionStarted = false, connectionGeneration
  const stop = () => {
    signal?.removeEventListener('abort', stop)
    if (connectionStarted && owners.get(pcm) === owner && pcm.generation === connectionGeneration) pcm.stop?.()
  }
  owner.stop = stop
  signal?.addEventListener('abort', stop, { once: true })
  try {
    if (cancelled()) throw Error('account changed')
    startAttempted = true
    const session = await post('/api/realtime', startBody)
    if (validId(session?.id)) sessionId = session.id
    if (cancelled() || !sessionId || session.status !== 'ACTIVE') throw Error('session unavailable')
    const grant = await post(`/api/realtime/${sessionId}/grant`)
    if (cancelled() || typeof grant?.token !== 'string' || !grant.token) throw Error('grant unavailable')
    const ready = pcm.connectReady({ port, account, session: sessionId, grant: grant.token })
    connectionStarted = true
    connectionGeneration = pcm.generation
    await ready
    if (cancelled()) throw Error('account changed')
    connected = true
    return { sessionId, stop }
  } catch {
    stop()
    let compensation = 'unconfirmed'
    if (!sessionId && startAttempted && signal?.aborted && isCurrent() && typeof get === 'function') {
      try {
        const query = new URLSearchParams({ accountId, requestId })
        const recovered = await get(`/api/realtime/diagnosis-by-request?${query}`)
        if (isCurrent() && validId(recovered?.id)) sessionId = recovered.id
      } catch { /* missing may mean the original request is still in flight */ }
    }
    if (!sessionId && startAttempted && !cancelled()) {
      try {
        const recovered = await post('/api/realtime', startBody)
        if (isCurrent() && validId(recovered?.id)) sessionId = recovered.id
      } catch { /* no reliable session identity: preserve unconfirmed state */ }
    }
    const latest = owners.get(pcm)
    const sharedRequest = latest !== owner && latest?.accountId === accountId && latest?.requestId === requestId
    if (sessionId && isCurrent() && !sharedRequest) {
      try {
        const result = await post(`/api/realtime/${sessionId}/abort-before-provider`, { accountId })
        if (result?.id === sessionId && result.status === 'PAUSED') compensation = 'confirmed'
      } catch { /* unknown provider cost and network failures cannot be treated as a refund */ }
    }
    const error = new Error('diagnosis connection failed')
    error.compensation = compensation
    error.sessionId = sessionId
    throw error
  } finally {
    if (!connected) signal?.removeEventListener('abort', stop)
  }
}
