// ProductDiagnosisBrowserTest and BeginnerBrowserJourneyIT start an isolated Spring server.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, rm } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { terminate } from './pcm-e2e-checks.js'

const beginner = process.argv[3] === 'beginner' ? await import('./beginner-journey.mjs') : null
const interview = process.argv[3] === "interview"
const apiPort = Number(process.argv[2])
assert(Number.isInteger(apiPort) && apiPort > 0 && apiPort <= 65535)
const { FIELDWARD_TEST_EMAIL: email, FIELDWARD_TEST_PASSWORD: password, FIELDWARD_REALTIME_SECRET: secret } = process.env
assert(email && password && secret, 'Run via ProductDiagnosisBrowserTest')
// Vite can expose prefixed environment variables. Only the Python process needs the service credential.
delete process.env.FIELDWARD_TEST_EMAIL
delete process.env.FIELDWARD_TEST_PASSWORD
delete process.env.FIELDWARD_REALTIME_SECRET
const web = fileURLToPath(new URL('../../web/', import.meta.url))
const runner = fileURLToPath(new URL(interview ? '../local_interview.py' : '../local_diagnosis.py', import.meta.url))
const temp = await mkdtemp(path.join(tmpdir(), 'fieldward-product-diagnosis-'))
let python, vite, chrome

async function until(label, probe, timeout = 12000) {
  const deadline = Date.now() + timeout
  do {
    const result = await probe()
    if (result) return result
    await sleep(70)
  } while (Date.now() < deadline)
  throw Error(`Timed out waiting for ${label}`)
}

// A private pipe keeps the browser debugger off the network. Only record protocol event types.
function devTools(browser) {
  const pending = new Map(), frames = new Map()
  let sequence = 0, buffer = '', sessionId
  browser.stdio[4].setEncoding('utf8').on('data', chunk => {
    buffer += chunk
    let boundary
    while ((boundary = buffer.indexOf('\0')) >= 0) {
      const message = JSON.parse(buffer.slice(0, boundary))
      buffer = buffer.slice(boundary + 1)
      const command = pending.get(message.id)
      if (command) {
        message.error ? command.reject(Error(message.error.message)) : command.resolve(message.result)
        pending.delete(message.id)
      } else if (message.sessionId === sessionId && /^Network.webSocketFrame(Sent|Received)$/.test(message.method)) {
        try {
          const { type } = JSON.parse(message.params.response.payloadData)
          const key = `${message.method}/${type}`
          frames.set(key, (frames.get(key) || 0) + 1)
        } catch { /* Vite also uses a WebSocket. */ }
      }
    }
  })
  const fail = () => {
    for (const { reject } of pending.values()) reject(Error('Chrome debugging pipe closed'))
    pending.clear()
  }
  browser.once('exit', fail)
  browser.stdio[3].on('error', fail)
  async function call(method, params = {}, target = sessionId) {
    const id = ++sequence
    let timer
    try {
      return await new Promise((resolve, reject) => {
        timer = setTimeout(() => reject(Error(`Chrome command timed out: ${method}`)), 5000)
        pending.set(id, { resolve, reject })
        browser.stdio[3].write(JSON.stringify({ id, method, params, sessionId: target }) + '\0')
      })
    } finally { clearTimeout(timer); pending.delete(id) }
  }
  return {
    call, frames,
    async attach() {
      const {targetId} = await call('Target.createTarget', { url: 'about:blank' })
      sessionId = (await call('Target.attachToTarget', {targetId, flatten: true})).sessionId
      await call('Network.enable')
      await call('Page.enable')
    },
    async evaluate(expression) {
      const value = await call('Runtime.evaluate', {expression, returnByValue: true, userGesture: true})
      if (value.exceptionDetails) throw Error('Page interaction failed')
      return value.result.value
    },
  }
}

try {
  python = spawn('python3', ['-u', runner, '--java-port', String(apiPort), ...(interview ? [] : ['--outbox', path.join(temp, 'outbox.sqlite')])], {
    env: {...process.env, FIELDWARD_REALTIME_SECRET: secret, PYTHONDONTWRITEBYTECODE: '1'}, stdio: ['ignore', 'pipe', 'inherit'],
  })
  let output = ''
  python.stdout.setEncoding('utf8').on('data', chunk => { output += chunk })
  await once(python, 'spawn')
  const pcmPort = await until('local diagnosis listener', () => {
    assert.equal(python.exitCode, null, 'Python diagnosis runner stopped')
    return output.match(/Local (?:diagnosis|interview) port: (\d+)/)?.[1]
  })
  process.env.FIELDWARD_API_PORT = String(apiPort)
  process.env.VITE_FIELDWARD_DIAGNOSIS_PORT = pcmPort
  if (interview) process.env.VITE_FIELDWARD_INTERVIEW_PORT = pcmPort
  process.chdir(web)
  const vitePath = createRequire(path.join(web, 'package.json')).resolve('vite')
  const {createServer} = await import(pathToFileURL(vitePath))
  vite = await createServer({ root: web, server: {host: '127.0.0.1', port: 0, hmr: false}, logLevel: 'error' })
  await vite.listen()
  const base = `http://127.0.0.1:${vite.httpServer.address().port}`
  const chromePath = process.env.CHROME_PATH || (process.platform === 'darwin' ? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' : 'chromium')
  chrome = spawn(chromePath, ['--headless=new', '--remote-debugging-pipe', '--disable-background-networking',
    '--no-first-run', '--no-default-browser-check', '--autoplay-policy=no-user-gesture-required',
    '--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream', '--user-data-dir=' + path.join(temp, 'chrome')],
    {stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe']})
  await once(chrome, 'spawn')
  const browser = devTools(chrome)
  await browser.attach()
  const evaluate = browser.evaluate
  await browser.call('Page.navigate', {url: base + '/login'})
  await until('login form', () => evaluate(`!!document.querySelector('#password')`))
  if (beginner) await beginner.registerBeginner({evaluate, until}, email, password)
  await evaluate(`(() => {
    const capture = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    window.capturedTracks = [];
    navigator.mediaDevices.getUserMedia = async options => {
      const stream = await capture(options); window.capturedTracks.push(...stream.getTracks()); return stream;
    };
  })()`)
  for (const [selector, value] of [['#email', email], ['#password', password]]) {
    await evaluate(`{ const field = document.querySelector(${JSON.stringify(selector)}); field.value = ${JSON.stringify(value)}; field.dispatchEvent(new Event('input', {bubbles:true})); }`)
  }
  await evaluate(`document.querySelector('button[type="submit"]').click()`)
  if (beginner) await beginner.enterBeginnerJourney({evaluate, until})
  await until('authenticated student workspace', () => evaluate(`location.pathname === '/workspace' && document.body.innerText.includes('学生工作台')`))
  const route = interview ? '/workspace/interview' : '/workspace/diagnosis'
  await until('workspace link', () => evaluate(`!!document.querySelector('main a[href="${route}"]')`))
  await evaluate(`document.querySelector('main a[href="${route}"]').click()`)
  await until('selected page', () => evaluate(`location.pathname === '${route}'`))
  async function clickButton(label) {
    await until(label, () => evaluate(`(() => { const button = [...document.querySelectorAll('button')].find(b => !b.disabled && b.textContent.trim() === ${JSON.stringify(label)}); if (button) button.click(); return !!button; })()`))
  }
  function waitForFrame(direction, type, count = 1) {
    return until(type, () => (browser.frames.get(`Network.webSocketFrame${direction}/${type}`) || 0) >= count)
  }
  if (interview) {
    await until('job selection', () => evaluate(`(() => { const choice = document.querySelector('input[value="job"]'); if (choice) choice.click(); return !!choice })()`))
    await until('synthetic job option', () => evaluate(`(() => {
      const option = [...document.querySelectorAll('option')].find(o => o.textContent.includes('后端实习合成岗位'));
      if (!option) return false;
      option.parentElement.value = option.value; option.parentElement.dispatchEvent(new Event('change', {bubbles:true})); return true;
    })()`))
  }
  await clickButton(interview ? '开始模拟面试' : '开始电话诊断')
  await waitForFrame('Received', 'opened')
  await clickButton('开始说话')
  await waitForFrame('Sent', 'pcm_chunk', 3)
  await clickButton('结束说话')
  await waitForFrame('Received', 'turn_complete')
  if (interview) {
    await until('visible follow-up', () => evaluate(`[...document.querySelectorAll('main p')].some(p => p.textContent.startsWith('追问：'))`))
    const chunks = browser.frames.get('Network.webSocketFrameSent/pcm_chunk')
    await clickButton('开始说话')
    await waitForFrame('Sent', 'pcm_chunk', chunks + 3)
    await clickButton('结束说话')
    await waitForFrame('Received','turn_complete',2)
  }
  await clickButton(interview ? '完成面试' : '完成诊断')
  await waitForFrame('Received', 'completed')
  if (interview) {
    await until('saved report with job title', () => evaluate(`location.pathname === '/workspace/interview-reports' && document.querySelector('article h2')?.textContent === '后端实习合成岗位' && document.querySelectorAll('article section').length === 2 && document.body.innerText.includes('回答要点')`))
    await clickButton('在旁聊中复习')
    await until('topic review conversation', () => evaluate(`location.pathname === '/workspace' && new URLSearchParams(location.search).has('side') && document.body.innerText.includes('面经复习')`))
  } else await until('visible diagnosis completion', () => evaluate(`document.querySelector('main [role="status"]')?.textContent.includes('诊断报告已完成')`))
  await until('released audio device', () => evaluate(`capturedTracks.length === 1 && capturedTracks[0].kind === 'audio' && capturedTracks[0].readyState === 'ended'`))
  if (beginner) await beginner.finishBeginnerJourney({evaluate, until})
  console.log(interview ? 'Job interview, two audio turns, saved report and topic chat passed.' : 'Phone diagnosis, report and audio cleanup passed.')
} finally {
  try { await terminate(chrome) }
  finally {
    try { await vite?.close() }
    finally { await terminate(python); await rm(temp, {recursive: true, force: true}) }
  }
}
