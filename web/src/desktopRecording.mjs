export function desktopRecording(getMedia, makeCapture) {
  const controller = new AbortController()
  let stream, capture, pending = false, chunks = [], size = 0
  function cancel() {
    controller.abort()
    capture?.stop()
    stream?.getTracks().forEach(track => track.stop())
    stream = capture = undefined
    chunks = []
    size = 0
  }
  return {
    async start() {
      if (controller.signal.aborted || pending) throw Error('录音已结束')
      pending = true
      try {
        stream = await getMedia({audio: true, video: false})
        if (controller.signal.aborted) throw Error('录音已取消')
        capture = await makeCapture(stream, chunk => {
          if (controller.signal.aborted || size + chunk.length > 16000 * 2 * 90) return
          chunks.push(chunk)
          size += chunk.length
        }, controller.signal)
        if (controller.signal.aborted) throw Error('录音已取消')
      } catch (e) { cancel(); throw e }
    },
    finish() {
      const result = new Blob(chunks, {type: 'application/octet-stream'})
      cancel()
      return result
    },
    cancel,
  }
}
