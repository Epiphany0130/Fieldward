// Local experiments only. Java and Python production realtime remain disabled.
export async function startDiagnosis({ post, get, pcm, accountId, directionId, requestId, port, isCurrent, signal }) {
  const account = Number(accountId)
  if (typeof accountId !== 'string' || !/^[1-9]\d*$/.test(accountId) || !Number.isSafeInteger(account) ||
      typeof directionId !== 'string' || !directionId.trim() || typeof requestId !== 'string' || !requestId.trim() ||
      !Number.isInteger(port) || port < 1 || port > 65535 || typeof post !== 'function' ||
      typeof pcm?.connectReady !== 'function' || typeof isCurrent !== 'function') throw Error('invalid diagnosis request')
  let sessionId
  let startAttempted = false
  const startBody = { purpose: 'DIAGNOSIS', mode: 'PHONE', accountId, directionId, requestId }
  const validId = value => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)
  const cancelled = () => signal?.aborted || !isCurrent()
  const stop = () => pcm.stop?.()
  signal?.addEventListener('abort', stop, { once: true })
  try {
    if (cancelled()) throw Error('account changed')
    startAttempted = true
    const session = await post('/api/realtime', startBody)
    if (validId(session?.id)) sessionId = session.id
    if (cancelled() || !sessionId || session.status !== 'ACTIVE') throw Error('session unavailable')
    const grant = await post(`/api/realtime/${sessionId}/grant`)
    if (cancelled() || typeof grant?.token !== 'string' || !grant.token) throw Error('grant unavailable')
    await pcm.connectReady({ port, account, session: sessionId, grant: grant.token })
    if (cancelled()) throw Error('account changed')
    return { sessionId }
  } catch {
    pcm.stop?.()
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
    if (sessionId && isCurrent()) {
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
    signal?.removeEventListener('abort', stop)
  }
}
