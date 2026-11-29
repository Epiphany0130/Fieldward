// Local fake transport harness only. No application or production entry point imports this.
export class FakeRealtimeClient {
  constructor({ getMedia, makeSocket, makeRecorder, onStatus }) {
    Object.assign(this, { getMedia, makeSocket, makeRecorder, onStatus })
    this.generation = 0
  }
  stop() {
    this.generation++
    if (this.recorder) {
      this.recorder.onerror = null
      if (this.recorder.state !== 'inactive') this.recorder.stop()
    }
    this.recorder = undefined
    this.stream?.getTracks().forEach(track => track.stop())
    this.stream = undefined
    if (this.socket) {
      this.socket.onclose = null
      this.socket.onmessage = null
      if (this.socket.readyState === 1) this.socket.send(JSON.stringify({ type: 'close' }))
      this.socket.close()
    }
    this.socket = undefined
  }
  async connect({ port, account, session, grant, mode }) {
    this.stop()
    const generation = this.generation
    try {
      const stream = await this.getMedia({ audio: true, video: mode === 'VIDEO' })
      if (generation !== this.generation) { stream.getTracks().forEach(track => track.stop()); return }
      this.stream = stream
      const socket = this.makeSocket(`ws://127.0.0.1:${port}/`)
      this.socket = socket
      let sequence = 0
      socket.onopen = () => socket.send(JSON.stringify({ type: 'open', account_id: account, session_id: session, grant, mode }))
      socket.onmessage = event => {
        if (generation !== this.generation) return
        let message
        try { message = JSON.parse(event.data) } catch { this.stop(); this.onStatus('连接异常，设备已关闭。'); return }
        if (message.type === 'opened') {
          this.onStatus('已连接本地假服务；媒体会被丢弃。')
          try {
            const recorder = this.makeRecorder(stream)
            this.recorder = recorder
            const fail = () => {
              if (generation === this.generation) { this.stop(); this.onStatus('媒体采集失败，设备已关闭。') }
            }
            let pending = Promise.resolve()
            recorder.onerror = fail
            recorder.ondataavailable = event => {
              if (!event.data.size) return pending
              pending = pending.then(async () => {
                if (generation !== this.generation) return
                const data = new Uint8Array(await event.data.arrayBuffer())
                if (generation !== this.generation || socket.readyState !== 1) return
                if (data.length > 45000) { this.stop(); this.onStatus('媒体帧过大，设备已关闭。'); return }
                let binary = ''
                data.forEach(byte => { binary += String.fromCharCode(byte) })
                socket.send(JSON.stringify({ type: 'media', sequence: sequence++, data: btoa(binary) }))
              }).catch(fail)
              return pending
            }
            recorder.start(250)
          } catch { this.stop(); this.onStatus('无法采集媒体，设备已关闭。') }
        } else if (message.type === 'error') { this.stop(); this.onStatus('假服务拒绝连接，设备已关闭。') }
      }
      socket.onclose = () => { if (generation === this.generation) { this.stop(); this.onStatus('连接已断开，设备已关闭。') } }
      socket.onerror = () => { if (generation === this.generation) { this.stop(); this.onStatus('连接失败，设备已关闭。') } }
    } catch { if (generation === this.generation) { this.stop(); this.onStatus('无法使用设备，请检查权限。') } }
  }
}
