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
    clearTimeout(this.completionTimer); this.completionTimer = undefined
    this.releaseCapture()
    this.recording = false; this.busy = false; this.ignoring = false
    if (this.socket) {
      this.socket.onmessage = this.socket.onclose = this.socket.onerror = null
      if (this.socket.readyState === 1 && !this.completing) this.socket.send(JSON.stringify({ type: 'close' }))
      this.socket.close(); this.socket = undefined
    }
    this.completing = false; this.opened = false
    this.output = []; this.outputBytes = 0
  }
  releaseCapture() {
    this.previewVideo?.(null)
    this.videoSampleAbort?.abort(); this.videoSampleAbort = undefined
    this.captureAbort?.abort(); this.captureAbort = undefined
    this.capture?.stop(); this.capture = undefined
    this.stream?.getTracks().forEach(track => track.stop()); this.stream = undefined
  }
  fail() {
    const status = this.completing ? (this.reportLabels?.uncertain ?? '诊断报告状态未确认，请查看报告记录。') : '测试连接或媒体采集失败，设备已关闭。'
    this.stop(); this.onStatus(status)
  }
  connectReady(args) {
    this.stop()
    const ready = new Promise((resolve, reject) => {
      this.readyResolve = resolve; this.readyReject = reject
      this.readyTimer = setTimeout(() => this.fail(), this.readyTimeoutMs ?? 15000)
    })
    const connecting = this.connect(args, true)
    connecting.catch(() => this.fail())
    return ready
  }
  async connect({ port, account, session, grant, mode = 'PHONE' }, alreadyStopped = false) {
    if (!alreadyStopped) this.stop()
    const generation = this.generation
    try {
      if (mode !== 'PHONE' && (mode !== 'VIDEO' || (!this.sampleLighting && !this.previewVideo))) throw Error('unsupported call mode')
      if (this.fixtureOnly && mode !== 'PHONE' && !this.allowFixtureVideo) throw Error('fixtures require phone mode')
      const stream = this.fixtureOnly && mode === 'PHONE' ? undefined : await this.getMedia({ audio: !this.fixtureOnly, video: mode === 'VIDEO' })
      if (generation !== this.generation) { stream?.getTracks().forEach(track => track.stop()); return }
      this.stream = stream
      let lighting, framing
      if (mode === 'VIDEO' && this.previewVideo) this.previewVideo(stream)
      else if (mode === 'VIDEO') {
        const sample = this.videoSampleAbort = new AbortController()
        try {
          const result = await this.sampleLighting(stream,sample.signal)
          lighting = typeof result === 'string' ? result : result.lighting
          framing = result?.framing
        }
        finally { stream.getVideoTracks().forEach(track => track.stop()) }
        if (generation !== this.generation) return
        this.videoSampleAbort = undefined
        if (!['DARK','BRIGHT','BACKLIT','EVEN'].includes(lighting)) throw Error('invalid lighting sample')
        if (framing !== undefined && !['UNASSESSED','FRAMED','EDGE','TILTED'].includes(framing)) throw Error('invalid framing sample')
      }
      const socket = this.socket = this.makeSocket(`ws://127.0.0.1:${port}/`)
      socket.onopen = () => socket.send(JSON.stringify({ type: 'open', account_id: account, session_id: session, grant, mode, ...(this.fixtureOnly ? {fixtureOnly:true} : {}), ...(lighting ? {lighting} : {}), ...(framing ? {framing} : {}) }))
      socket.onmessage = async event => {
        if (generation !== this.generation) return
        try {
          const message = JSON.parse(event.data)
          if (message.type === 'opened') {
            if (this.opened) throw Error('duplicate handshake')
            this.opened = true
            if (!this.fixtureOnly) {
              this.captureAbort = new AbortController()
              const capture = await this.makeCapture(stream, bytes => {
                if (generation === this.generation) this.sendChunk(bytes)
              }, this.captureAbort.signal)
              if (generation !== this.generation) { capture.stop(); return }
              this.capture = capture
            }
            this.onQuestion?.(message.question)
            this.onStatus(this.fixtureOnly ? '已连接合成语音演练。' : '已连接本地 PCM 假服务。')
            clearTimeout(this.readyTimer); this.readyTimer = undefined
            this.readyResolve?.(); this.readyResolve = this.readyReject = undefined
          } else if (message.type === 'completed' && this.completing) {
            this.stop(); this.onStatus(this.reportLabels?.completed ?? '诊断报告已完成。'); this.onCompleted?.()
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
            this.onTurnComplete?.(message.question)
            const audio = new Uint8Array(this.outputBytes); let offset = 0
            for (const bytes of this.output) { audio.set(bytes, offset); offset += bytes.length }
            this.output = []; this.outputBytes = 0
            if (audio.length) this.playAudio(audio)
            this.onStatus(`测试完成：理解 ${message.understanding_usage?.total_tokens ?? '未知'}，语音 ${message.tts_usage?.total_tokens ?? '未知'} tokens。`)
          } else if (message.type === 'error' || message.type === 'turn_error') throw Error('server error')
        } catch { if (generation === this.generation) this.fail() }
      }
      socket.onclose = socket.onerror = () => { if (generation === this.generation) this.fail() }
    } catch { if (generation === this.generation) this.fail() }
  }
  submitFixture(answer) {
    if (!this.fixtureOnly || !this.opened || this.busy || this.completing || this.socket?.readyState !== 1) return
    this.busy = true
    this.socket.send(JSON.stringify({type:'fixture_answer', answer}))
  }
  startTurn() {
    if (!this.capture || this.recording || this.busy || this.completing || this.socket?.readyState !== 1) return
    this.output = []; this.outputBytes = 0; this.sequence = 0; this.inputBytes = 0; this.recording = true; this.busy = true
    this.socket.send(JSON.stringify({ type: 'pcm_start', encoding: 'pcm_s16le', sample_rate: 16000, channels: 1 }))
  }
  sendChunk(bytes) {
    if (!this.recording) return
    if (!(bytes instanceof Uint8Array) || !bytes.length || bytes.length > 45000 || this.socket.bufferedAmount > 65536) { this.fail(); return }
    const chunk = bytes.subarray(0, MAX_INPUT - this.inputBytes)
    this.inputBytes += chunk.length
    let binary = ''; chunk.forEach(byte => { binary += String.fromCharCode(byte) })
    this.socket.send(JSON.stringify({ type: 'pcm_chunk', sequence: this.sequence++, data: btoa(binary) }))
    if (this.ending || this.inputBytes === MAX_INPUT) this.finishTurn()
  }
  finishTurn() {
    clearTimeout(this.endTimer); this.ending = false
    if (this.recording) { this.recording = false; this.socket.send(JSON.stringify({ type: 'pcm_end' })) }
  }
  endTurn() {
    if (this.recording && !this.ending) { this.ending = true; this.endTimer = setTimeout(() => this.finishTurn(), 600) }
  }
  completeDiagnosis() {
    if (!(this.capture || (this.fixtureOnly && this.opened)) || this.busy || this.ignoring || this.completing || this.socket?.readyState !== 1) return
    this.completing = true
    this.releaseCapture()
    try {
      this.socket.send(JSON.stringify({ type: 'complete', finish_request: crypto.randomUUID(), report_event: crypto.randomUUID() }))
      // Allow time for the server's 30-second report deadline and the acknowledgement.
      this.completionTimer = setTimeout(() => this.fail(), 35000)
      this.onStatus(this.reportLabels?.generating ?? '正在生成诊断报告。')
    } catch { this.fail() }
  }
  interrupt() {
    if (this.completing) return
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
