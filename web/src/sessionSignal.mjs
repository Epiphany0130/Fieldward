const channelName = 'fieldward-session-change'

export function announceSessionChange() {
  if (typeof BroadcastChannel !== 'undefined') {
    const channel = new BroadcastChannel(channelName)
    channel.postMessage('changed')
    channel.close()
  } else {
    try { localStorage.setItem(channelName, crypto.randomUUID()) } catch { /* focus revalidates the session */ }
  }
}

export function observeSessionChanges(invalidate) {
  if (typeof BroadcastChannel !== 'undefined') {
    const channel = new BroadcastChannel(channelName)
    channel.onmessage = event => { if (event.data === 'changed') invalidate() }
    return () => channel.close()
  }
  const handle = event => { if (event.key === channelName) invalidate() }
  window.addEventListener('storage', handle)
  return () => window.removeEventListener('storage', handle)
}
