import { PcmClient, makePcmCapture } from '/pcm-client.js'

async function run() {
  const config = await (await fetch('config')).json()
  const context = new AudioContext()
  const destination = context.createMediaStreamDestination()
  const tone = context.createOscillator()
  tone.frequency.value = 440
  tone.connect(destination)
  tone.start()
  let captured, turnDone, reportDone
  let activeSamples = 0
  const capture = new Promise(resolve => { captured = resolve })
  const turn = new Promise(resolve => { turnDone = resolve })
  const report = new Promise(resolve => { reportDone = resolve })
  const client = new PcmClient({
    getMedia: async () => destination.stream,
    makeSocket: address => new WebSocket(address),
    makeCapture: (stream, emit, signal) => makePcmCapture(stream, bytes => {
      emit(bytes)
      if (!client.recording) return
      const samples = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
      for (let offset = 0; offset < samples.byteLength; offset += 2) {
        if (Math.abs(samples.getInt16(offset, true)) > 512) activeSamples++
      }
      if (activeSamples >= 8192) captured()
    }, signal),
    playAudio: bytes => {
      if (new TextDecoder().decode(bytes) !== 'synthetic-audio') throw Error('unexpected turn audio')
      turnDone()
    },
    onStatus: status => { if (status.includes('诊断报告已完成')) reportDone() },
  })
  try {
    await context.resume()
    await client.connectReady(config)
    client.startTurn()
    await capture
    client.endTurn()
    await turn
    client.completeDiagnosis()
    await report
    if (destination.stream.getTracks().some(track => track.readyState !== 'ended')) throw Error('capture still active')
  } finally {
    client.stop()
    tone.stop()
    await context.close()
  }
}

run().then(() => fetch('result', {method: 'POST', body: 'passed'}),
           () => fetch('result', {method: 'POST', body: 'failed'}))
