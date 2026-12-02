import { PcmClient, makePcmCapture } from '../../realtime-service/browser-test/pcm-client.js'

export function browserPhone({ onPlaybackError, ...events }) {
  let audio, url
  function stopAudio() {
    audio?.pause()
    audio = undefined
    if (url) URL.revokeObjectURL(url)
    url = undefined
  }
  return new PcmClient({
    getMedia: constraints => navigator.mediaDevices.getUserMedia(constraints),
    makeSocket: address => new WebSocket(address),
    makeCapture: makePcmCapture,
    stopAudio,
    playAudio(bytes) {
      stopAudio()
      url = URL.createObjectURL(new Blob([bytes], {type:'audio/wav'}))
      const current = audio = new Audio(url)
      current.onended = () => { if (audio === current) stopAudio() }
      current.play().catch(() => { if (audio === current) onPlaybackError() })
    },
    ...events,
  })
}
