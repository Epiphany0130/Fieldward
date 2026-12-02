export function watchCallCredits(accountId, stage, update, read = fetch) {
  const query = new URLSearchParams({ accountId, stage })
  const lifetime = new AbortController()
  let timer
  async function refresh() {
    try {
      const response = await read('/api/realtime/call-credits?' + query, {
        credentials: 'same-origin', cache: 'no-store', redirect: 'error',
        signal: AbortSignal.any([lifetime.signal, AbortSignal.timeout(8000)]),
      })
      if (!response.ok) throw Error('credit availability unavailable')
      const snapshot = await response.json()
      if (!lifetime.signal.aborted) update(snapshot)
    } catch {
      if (!lifetime.signal.aborted) update(null)
    } finally {
      if (!lifetime.signal.aborted) timer = setTimeout(refresh, 15000)
    }
  }
  void refresh()
  return () => {
    lifetime.abort()
    clearTimeout(timer)
  }
}
