import { observeSessionChanges } from './sessionSignal.mjs'
import { startIntentDiagnosis } from '../../realtime-service/browser-test/java-diagnosis.js'
import { javaHttp } from '../../realtime-service/browser-test/java-http.js'
import { browserPhone } from './browserPhone.mjs'

export function localDiagnosisPort(dev, protocol, hostname, value) {
  if (!dev || protocol !== 'http:' || !['localhost', '127.0.0.1'].includes(hostname) || !/^[1-9]\d{0,4}$/.test(value)) return
  const port = Number(value)
  if (port <= 65535) return port
}

const pending = new Set()
const warning = '上次连接的积分预留状态未确认，请先查看积分记录。'

export function createProductDiagnosis({ port, getAccount, onState, pcm, fixtureOnly = false, post = javaHttp().post }) {
  let controller, connection, generation = 0
  function stop() {
    generation++
    connection?.stop()
    connection = undefined
    controller?.abort()
    controller = undefined
    onState('已断开', false)
  }
  async function start(directionId, mode = 'PHONE', resumeSessionId) {
    const accountId = getAccount()
    if (!['PHONE','VIDEO'].includes(mode) || !port || !accountId || !directionId || controller || pending.has(accountId)) return
    const epoch = ++generation
    controller = new AbortController()
    pending.add(accountId)
    onState('连接中', false)
    try {
      const result = await startIntentDiagnosis({ port, post, pcm, accountId, directionId, mode, resumeSessionId,
        signal: controller.signal, isCurrent: () => getAccount() === accountId })
      if (generation !== epoch || getAccount() !== accountId) { result.stop(); return }
      connection = result
      onState('已连接', true)
    } catch (error) {
      if (getAccount() !== accountId) return
      if (generation === epoch) controller = undefined
      if (error.compensation === 'unconfirmed') onState(warning, false)
      else if (generation === epoch) {
        const message = error.code === 'DIAGNOSIS_RESERVATION_HELD'
          ? '上一次诊断仍有积分预留，请先核实积分记录。'
          : fixtureOnly ? '合成演练连接失败，请检查简历中的示例项目和本地 MiMo 服务。'
          : (mode === 'VIDEO' ? '连接失败，请检查摄像头、麦克风的设备权限和本地服务后重试。' : '连接失败，请检查麦克风权限和本地服务后重试。')
        onState(message, false)
      }
    } finally {
      pending.delete(accountId)
    }
  }
  return { start, stop }
}

async function readSessionAccount() {
  const response = await fetch('/api/auth/me', { credentials: 'same-origin', cache: 'no-store', redirect: 'error',
    signal: AbortSignal.timeout(8000) })
  if (response.status === 401) return undefined
  if (!response.ok) throw Error('session unavailable')
  return (await response.json()).id
}

export function browserDiagnosis({ port, getAccount, onState, onInvalidated, onCompleted, onQuestion, fixtureOnly = false, verifyAccount = readSessionAccount }) {
  let connected = false
  const pcm = browserPhone({
    fixtureOnly, readyTimeoutMs: fixtureOnly ? 35000 : undefined,
    onCompleted, onQuestion, onTurnComplete: onQuestion,
    onPlaybackError: () => onState('浏览器阻止了音频播放。', true),
    onStatus(text) {
      if (!connected) return
      if (!pcm.socket) flow.stop()
      onState(text, Boolean(pcm.socket))
    },
  })
  let invalidated = false, generation = 0
  const currentOwner = () => invalidated ? undefined : getAccount()
  const flow = createProductDiagnosis({ port, getAccount: currentOwner, pcm, fixtureOnly, onState(text, ready) {
    connected = ready
    onState(text, ready)
  } })
  function stop() {
    generation++
    flow.stop()
  }
  function invalidate() {
    if (invalidated) return
    invalidated = true
    stop()
    onState('登录状态已变化，请重新进入诊断。', false)
    onInvalidated?.()
  }
  const unsubscribe = observeSessionChanges(invalidate)
  async function validate(epoch) {
    const owner = currentOwner()
    if (!owner) return false
    try {
      const verified = await verifyAccount()
      if (epoch !== generation) return false
      if (verified !== owner || owner !== currentOwner()) { invalidate(); return false }
      return true
    } catch {
      if (epoch === generation) {
        stop()
        onState('无法核实登录状态，请重试。', false)
      }
      return false
    }
  }
  return { stop,
    async start(directionId, mode = 'PHONE', resumeSessionId) {
      const epoch = ++generation
      if (await validate(epoch) && epoch === generation) await flow.start(directionId, mode, resumeSessionId)
    },
    async revalidate() { await validate(generation) },
    dispose() { unsubscribe(); stop() },
    startTurn: () => pcm.startTurn(), endTurn: () => pcm.endTurn(),
    submitFixture: answer => pcm.submitFixture(answer),
    complete: () => pcm.completeDiagnosis() }
}
