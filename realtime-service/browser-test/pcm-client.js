// Local test client only. Captured data is never persisted.
const MAX_INPUT = 320000, MAX_OUTPUT = 2 * 1024 * 1024
export class PcmClient {
  constructor(dependencies) { Object.assign(this, dependencies); this.generation = 0 }
  stop() {
    this.generation++
    clearTimeout(this.readyTimer); this.readyTimer = undefined
    this.readyReject?.(Error('connection stopped')); this.readyResolve = this.readyReject = undefined
    this.stopAudio?.()
    clearTimeout(this.endTimer); this.ending = false
    this.captureAbort?.abort(); this.captureAbort = undefined
    this.recording = false; this.busy = false; this.ignoring = false
    this.capture?.stop(); this.capture = undefined
    this.stream?.getTracks().forEach(track => track.stop()); this.stream = undefined
    if (this.socket) {
      this.socket.onmessage = this.socket.onclose = this.socket.onerror = null
      if (this.socket.readyState === 1) this.socket.send(JSON.stringify({ type: 'close' }))
      this.socket.close(); this.socket = undefined
    }
    this.output = []; this.outputBytes = 0
  }
  fail() { this.stop(); this.onStatus('测试连接或媒体采集失败，设备已关闭。') }
  connectReady(args) {
    this.stop()
    const ready = new Promise((resolve, reject) => {
      this.readyResolve = resolve; this.readyReject = reject
      this.readyTimer = setTimeout(() => this.fail(), 15000)
    })
    const connecting = this.connect(args, true)
    connecting.catch(() => this.fail())
    return ready
  }
  async connect({ port, account, session, grant }, alreadyStopped = false) {
    if (!alreadyStopped) this.stop()
    const generation = this.generation
    try {
      const stream = await this.getMedia({ audio: true, video: false })
      if (generation !== this.generation) { stream.getTracks().forEach(track => track.stop()); return }
      this.stream = stream
      const socket = this.socket = this.makeSocket(`ws://127.0.0.1:${port}/`)
      socket.onopen = () => socket.send(JSON.stringify({ type: 'open', account_id: account, session_id: session, grant, mode: 'PHONE' }))
      socket.onmessage = async event => {
        if (generation !== this.generation) return
        try {
          const message = JSON.parse(event.data)
          if (message.type === 'opened') {
            if (this.captureAbort || this.capture) throw Error('duplicate handshake')
            this.captureAbort = new AbortController()
            const capture = await this.makeCapture(stream, bytes => {
              if (generation === this.generation) this.sendChunk(bytes)
            }, this.captureAbort.signal)
            if (generation !== this.generation) { capture.stop(); return }
            this.capture = capture; this.onStatus('已连接本地 PCM 假服务。')
            clearTimeout(this.readyTimer); this.readyTimer = undefined
            this.readyResolve?.(); this.readyResolve = this.readyReject = undefined
          } else if (message.type === 'interrupted') {
            this.busy = false; this.ignoring = false; this.output = []; this.outputBytes = 0
          } else if (message.type === 'audio_chunk') {
            if (this.ignoring) return
            if (message.sequence !== this.output.length || typeof message.data !== 'string') throw Error('bad audio')
            const raw = atob(message.data), bytes = Uint8Array.from(raw, c => c.charCodeAt(0))
            if ((this.outputBytes += bytes.length) > MAX_OUTPUT) throw Error('audio too large')
            this.output.push(bytes)
          } else if (message.type === 'turn_complete') {
            if (this.ignoring) return
            this.busy = false
            const audio = new Uint8Array(this.outputBytes); let offset = 0
            for (const bytes of this.output) { audio.set(bytes, offset); offset += bytes.length }
            this.output = []; this.outputBytes = 0; this.playAudio(audio)
            this.onStatus(`测试完成：理解 ${message.understanding_usage?.total_tokens ?? '未知'}，语音 ${message.tts_usage?.total_tokens ?? '未知'} tokens。`)
          } else if (message.type === 'error' || message.type === 'turn_error') throw Error('server error')
        } catch { if (generation === this.generation) this.fail() }
      }
      socket.onclose = socket.onerror = () => { if (generation === this.generation) this.fail() }
    } catch { if (generation === this.generation) this.fail() }
  }
  startTurn() {
    if (!this.capture || this.recording || this.busy || this.socket?.readyState !== 1) return
    this.output = []; this.outputBytes = 0; this.sequence = 0; this.inputBytes = 0; this.recording = true; this.busy = true
    this.socket.send(JSON.stringify({ type: 'pcm_start', encoding: 'pcm_s16le', sample_rate: 16000, channels: 1 }))
  }
  sendChunk(bytes) {
    if (!this.recording) return
    if (!(bytes instanceof Uint8Array) || !bytes.length || bytes.length > 45000 || (this.inputBytes += bytes.length) > MAX_INPUT || this.socket.bufferedAmount > 65536) { this.fail(); return }
    let binary = ''; bytes.forEach(byte => { binary += String.fromCharCode(byte) })
    this.socket.send(JSON.stringify({ type: 'pcm_chunk', sequence: this.sequence++, data: btoa(binary) }))
    if (this.ending) this.finishTurn()
  }
  finishTurn() {
    clearTimeout(this.endTimer); this.ending = false
    if (this.recording) { this.recording = false; this.socket.send(JSON.stringify({ type: 'pcm_end' })) }
  }
  endTurn() {
    if (this.recording && !this.ending) { this.ending = true; this.endTimer = setTimeout(() => this.finishTurn(), 600) }
  }
  interrupt() {
    this.stopAudio?.()
    clearTimeout(this.endTimer); this.ending = false
    if (this.socket?.readyState === 1) this.socket.send(JSON.stringify({ type: 'interrupt' }))
    this.recording = false; this.ignoring = true; this.output = []; this.outputBytes = 0
  }
}

// Refuse unsupported rates; MediaRecorder chunks are encoded and are never used here.
export async function makePcmCapture(stream, emit, signal) {
  const context = new AudioContext({ sampleRate: 16000 })
  let source, node, closed = false
  const stop = () => {
    if (closed) return
    closed = true
    if (node) { node.onaudioprocess = null; node.disconnect() }
    source?.disconnect()
    void context.close()
  }
  signal.addEventListener('abort', stop, { once: true })
  if (signal.aborted) { stop(); throw Error('capture cancelled') }
  try {
    if (context.sampleRate !== 16000) throw Error('16 kHz capture unavailable')
    source = context.createMediaStreamSource(stream)
    node = context.createScriptProcessor(4096, 1, 1)
    node.onaudioprocess = event => {
      const samples = event.inputBuffer.getChannelData(0), bytes = new Uint8Array(samples.length * 2)
      const view = new DataView(bytes.buffer)
      for (let i = 0; i < samples.length; i++) { const v = Math.max(-1, Math.min(1, samples[i])); view.setInt16(i * 2, v < 0 ? v * 32768 : v * 32767, true) }
      emit(bytes)
    }
    source.connect(node); node.connect(context.destination)
    await context.resume()
    if (signal.aborted) throw Error('capture cancelled')
    return { stop }
  } catch (error) { stop(); throw error }
}
