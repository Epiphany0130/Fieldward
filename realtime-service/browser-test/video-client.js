// Isolated fake-only client. sample() must supply synthetic RGB pixels.
export class VideoClient {
  constructor(dependencies) { Object.assign(this, dependencies); this.generation = 0 }
  stop() {
    this.generation++
    clearTimeout(this.timer); clearTimeout(this.responseTimer)
    this.stream?.getTracks().forEach(track => track.stop()); this.stream = undefined
    if (this.socket) {
      this.socket.onopen = this.socket.onmessage = this.socket.onclose = this.socket.onerror = null
      const socket = this.socket
      this.socket = undefined
      try { if (socket.readyState === 1) socket.send(JSON.stringify({ type: 'close' })) }
      catch { /* The connection may already be broken. */ }
      finally { try { socket.close() } catch { /* Cleanup remains best effort. */ } }
    }
  }
  async connect({ mode, port, account, session, grant }) {
    this.stop()
    const generation = this.generation
    if (!['PHONE', 'VIDEO'].includes(mode)) throw Error('invalid mode')
    try {
      const stream = mode === 'VIDEO' ? await this.getMedia({ audio: false, video: true }) : undefined
      if (generation !== this.generation) { stream?.getTracks().forEach(track => track.stop()); return }
      this.stream = stream
      const socket = this.socket = this.makeSocket(`ws://127.0.0.1:${port}/`)
      let count = 0, replies = 0, opened = false
      const fail = () => { if (generation === this.generation) { this.stop(); this.onStatus('连接或采集失败，设备已关闭。') } }
      const capture = async () => {
        try {
          const frame = await this.sample(stream)
          if (generation !== this.generation) return
          const { pixels, width, height } = frame
          if (!(pixels instanceof Uint8Array) || !Number.isInteger(width) || !Number.isInteger(height) || width < 1 || height < 1 || width > 100 || height > 100 || pixels.length !== width * height * 3 || socket.readyState !== 1 || socket.bufferedAmount > 65536) throw Error('invalid frame')
          let binary = ''; pixels.forEach(byte => { binary += String.fromCharCode(byte) })
          socket.send(JSON.stringify({ type: 'frame', width, height, data: btoa(binary) }))
          if (++count < 10) this.timer = setTimeout(capture, 2100)
          else this.responseTimer = setTimeout(fail, 5000)
        } catch { fail() }
      }
      socket.onopen = () => socket.send(JSON.stringify({ type: 'open', account_id: account, session_id: session, grant, mode }))
      socket.onmessage = event => {
        try {
          const message = JSON.parse(event.data)
          if (message.type === 'opened' && !opened && message.capabilities?.audio === false && message.capabilities?.video === (mode === 'VIDEO')) {
            opened = true
            if (mode === 'VIDEO') void capture()
          } else if (message.type === 'advice' && opened && mode === 'VIDEO' && typeof message.presentationAdvice === 'string') { this.onAdvice(message.presentationAdvice); if (++replies === 10 && count === 10) this.stop() }
          else if (message.type === 'error') fail()
          else throw Error('invalid response')
        } catch { fail() }
      }
      socket.onerror = socket.onclose = fail
    } catch { if (generation === this.generation) { this.stop(); this.onStatus('无法使用设备。') } }
  }
  interrupt() { this.stop() }
}
