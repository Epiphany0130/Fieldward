function localChinese(engine) {
  try { return engine?.getVoices().find(voice => voice.localService && /^zh(?:[-_]|$)/i.test(voice.lang)) }
  catch { return undefined }
}

async function waitForVoice(engine, signal) {
  const ready = localChinese(engine)
  if (ready || !engine || signal.aborted) return ready
  return new Promise(resolve => {
    function finish() {
      clearTimeout(timer)
      engine.removeEventListener('voiceschanged', changed)
      signal.removeEventListener('abort', finish)
      resolve(localChinese(engine))
    }
    function changed() { if (localChinese(engine)) finish() }
    const timer = setTimeout(finish, 350)
    engine.addEventListener('voiceschanged', changed)
    signal.addEventListener('abort', finish, {once:true})
  })
}

// JS string offsets match the host's UTF-16 input limit. Prefer a sentence boundary,
// then a clause or word boundary. A single long word can split between code points.
function speechParts(text) {
  const parts = []
  while (text.length > 500) {
    const head = text.slice(0,500)
    const sentence = head.match(/^([\s\S]*[。！？.!?\n])/u)
    const clause = sentence || head.match(/^([\s\S]*[，,；;、\s])/u)
    const end = clause?.[1].length || (/[\uD800-\uDBFF]$/.test(head) ? 499 : 500)
    const part = text.slice(0,end)
    if (part.trim()) parts.push(part)
    text = text.slice(end)
  }
  if (text.trim()) parts.push(text)
  return parts
}

export function questionPlayback({engine,utterance,player,load,status}) {
  let controller, native, watchdog, url, question, replay
  function stopNative() {
    clearTimeout(watchdog)
    if (native) {
      native.onstart = native.onend = native.onerror = null
      native = undefined
      engine.cancel()
    }
  }
  function clearAudio() {
    player.onended = null
    replay = undefined
    if (url) {
      player.pause()
      player.removeAttribute('src')
      player.load()
      URL.revokeObjectURL(url)
      url = undefined
    }
  }
  function stop() {
    controller?.abort()
    stopNative()
    clearAudio()
    question = undefined
  }
  async function speak(text) {
    if (replay && text === question) return replay()
    stop()
    if (!text?.trim()) return
    controller = new AbortController()
    const {signal} = controller
    question = text
    const parts = speechParts(text)
    let voice = await waitForVoice(engine,signal)

    async function readPart(index) {
      if (signal.aborted || index >= parts.length) return
      clearAudio()
      const part = parts[index]
      let requested = false
      async function hostAudio() {
        if (signal.aborted || requested) return
        requested = true
        voice = undefined
        stopNative()
        try {
          const blob = await load(part,signal)
          if (signal.aborted) return
          url = URL.createObjectURL(blob)
          player.src = url
          const play = async () => {
            try {
              player.currentTime = 0
              await player.play()
              if (!signal.aborted) status('')
            } catch {
              if (!signal.aborted) status('问题音频已准备好，请点击“朗读问题”播放。')
            }
          }
          replay = play
          player.onended = () => {
            if (index+1 === parts.length && parts.length > 1) replay = undefined
            return readPart(index+1)
          }
          await play()
        } catch {
          if (!signal.aborted) status('本机暂时无法朗读，请点击“朗读问题”重试或阅读当前问题。')
        }
      }
      if (!voice) return hostAudio()
      try {
        native = utterance(part)
        native.voice = voice
        native.lang = voice.lang
        let started = false
        native.onstart = () => {
          started = true
          clearTimeout(watchdog)
          if (!signal.aborted) status('')
        }
        native.onend = () => {
          clearTimeout(watchdog)
          if (!started) return hostAudio()
          native = undefined
          return readPart(index+1)
        }
        native.onerror = hostAudio
        watchdog = setTimeout(hostAudio,2000)
        engine.speak(native)
      } catch { await hostAudio() }
    }
    return readPart(0)
  }
  return {speak,stop}
}
