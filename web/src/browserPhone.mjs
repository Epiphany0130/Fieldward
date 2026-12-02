import { PcmClient, makePcmCapture } from '../../realtime-service/browser-test/pcm-client.js'

const WIDTH=32, HEIGHT=24

export function classifyLighting(rgba) {
  if (rgba.length!==WIDTH*HEIGHT*4) throw Error('incomplete camera frame')
  let total=0, centre=0
  for (let y=0; y<HEIGHT; y++) {
    for (let x=0; x<WIDTH; x++) {
      const i=(y*WIDTH+x)*4
      const luma=(54*rgba[i]+183*rgba[i+1]+19*rgba[i+2])/256
      total+=luma
      if (x>=WIDTH/4 && x<3*WIDTH/4 && y>=HEIGHT/4 && y<3*HEIGHT/4) centre+=luma
    }
  }
  const average=total/(WIDTH*HEIGHT)
  if (average<60) return 'DARK'
  if (average>205) return 'BRIGHT'
  if (average-centre/(WIDTH*HEIGHT/4)>40) return 'BACKLIT'
  return 'EVEN'
}

async function sampleLighting(stream, signal) {
  const video=document.createElement('video')
  video.muted=true
  video.playsInline=true
  video.srcObject=new MediaStream(stream.getVideoTracks())
  let callback, cancel
  try {
    await new Promise((resolve,reject) => {
      cancel=()=>reject(new Error('camera sampling stopped'))
      if (signal.aborted) return cancel()
      signal.addEventListener('abort',cancel,{once:true})
      callback=video.requestVideoFrameCallback(resolve)
      video.play().catch(reject)
    })
    if (signal.aborted || !video.videoWidth) throw Error('camera unavailable')
    const canvas=document.createElement('canvas')
    canvas.width=WIDTH
    canvas.height=HEIGHT
    const context=canvas.getContext('2d')
    try {
      context.drawImage(video,0,0,WIDTH,HEIGHT)
      return classifyLighting(context.getImageData(0,0,WIDTH,HEIGHT).data)
    } finally { canvas.width=0; canvas.height=0 }
  } finally {
    signal.removeEventListener('abort',cancel)
    if (callback!==undefined) video.cancelVideoFrameCallback(callback)
    video.pause()
    video.srcObject=null
  }
}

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
    sampleLighting,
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
