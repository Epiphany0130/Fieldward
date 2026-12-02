// ProductDiagnosisBrowserTest and BeginnerBrowserJourneyIT start an isolated Spring server.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, rm } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { createServer as createTcpServer } from 'node:net'
import path from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'
import {registerStudent} from './student-browser-actions.mjs'
import { terminate } from './pcm-e2e-checks.js'

const scenario = process.argv[3] || 'diagnosis'
const learning = scenario === 'learning'
assert(['learning','diagnosis','interview','beginner','experienced','direction-chat','video-interview','video-diagnosis','video-diagnosis-mobile','paused-diagnosis'].includes(scenario))
const beginner = ['beginner','direction-chat'].includes(scenario) ? await import('./beginner-journey.mjs') : null
const videoInterview = scenario === 'video-interview'
const videoDiagnosis = scenario.startsWith('video-diagnosis')
const videoCall = videoInterview || videoDiagnosis
const referenceCamera = videoCall && process.env.FIELDWARD_POSE_REFERENCE_CAMERA
const expectedFraming = referenceCamera ? '双肩均在画面内' : '肩部构图未评估'
const diagnosisStart = videoDiagnosis ? '开始视频诊断' : '开始电话诊断'
const interview = scenario === 'interview' || videoInterview
const experienced = scenario === 'experienced' ? await import('./experienced-journey.mjs') : null
const upload = process.env.FIELDWARD_TEST_DOCX
const expectedSource = process.env.FIELDWARD_TEST_SOURCE
delete process.env.FIELDWARD_TEST_DOCX
delete process.env.FIELDWARD_TEST_SOURCE
const apiPort = Number(process.argv[2])
assert(Number.isInteger(apiPort) && apiPort > 0 && apiPort <= 65535)
const { FIELDWARD_TEST_EMAIL: email, FIELDWARD_TEST_PASSWORD: password, FIELDWARD_REALTIME_SECRET: secret } = process.env
assert(email && password && secret, 'Run via ProductDiagnosisBrowserTest')
// Vite can expose prefixed environment variables. Only the Python process needs the service credential.
delete process.env.FIELDWARD_TEST_EMAIL
delete process.env.FIELDWARD_TEST_PASSWORD
delete process.env.FIELDWARD_REALTIME_SECRET
const web = fileURLToPath(new URL('../../web/', import.meta.url))
const temp = await mkdtemp(path.join(tmpdir(), 'fieldward-product-diagnosis-'))
const children = []
let vite, chrome, blockingProxy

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
  let popupGuard = false, popupClosed = false, popupUrl = null, popupError = null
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
      } else if (message.method === 'Page.javascriptDialogOpening' && message.params.type === 'confirm'
          && message.params.message.includes('转换会替换当前已保存的简历草稿')) {
        void call('Page.handleJavaScriptDialog', {accept:true}, message.sessionId).catch(error => { popupError = error })
      } else if (popupGuard && message.method === 'Page.windowOpen' && message.sessionId === sessionId) {
        popupUrl = message.params.url
      } else if (popupGuard && message.method === 'Target.attachedToTarget' && message.params.waitingForDebugger
          && message.params.targetInfo.type === 'page') {
        void call('Target.closeTarget', {targetId:message.params.targetInfo.targetId}, null)
          .then(() => { popupClosed = true }).catch(error => { popupError = error })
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
        browser.stdio[3].write(JSON.stringify({ id, method, params, sessionId: target || undefined }) + '\0')
      })
    } finally { clearTimeout(timer); pending.delete(id) }
  }
  return {
    call, frames,
    async blockExternalPopups() {
      popupGuard = true
      await call('Target.setAutoAttach', {autoAttach:true,waitForDebuggerOnStart:true,flatten:true,filter:[{type:'page'}]}, null)
    },
    blockedPopup() {
      if (popupError) throw popupError
      return popupClosed && popupUrl
    },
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

async function startLocalService(kind) {
  const script = fileURLToPath(new URL('../local_' + kind + '.py', import.meta.url))
  const args = ['-u', script, '--java-port', String(apiPort)]
  if (kind === 'diagnosis') args.push('--outbox', path.join(temp,'outbox.sqlite'))
  const child = spawn('python3', args, {
    env:{...process.env, FIELDWARD_REALTIME_SECRET:secret, PYTHONDONTWRITEBYTECODE:'1'}, stdio:['ignore','pipe','inherit'],
  })
  children.push(child)
  let output = ''
  child.stdout.setEncoding('utf8').on('data', chunk => { output += chunk })
  await once(child, 'spawn')
  return until('local ' + kind + ' listener', () => {
    assert.equal(child.exitCode,null)
    return output.match(/Local (?:diagnosis|interview|learning) port: (\d+)/)?.[1]
  })
}

async function runJourney() {
  process.env.FIELDWARD_API_PORT = String(apiPort)
  if (learning) process.env.VITE_FIELDWARD_LEARNING_PORT = await startLocalService('learning')
  if (!interview && !learning) process.env.VITE_FIELDWARD_DIAGNOSIS_PORT = await startLocalService('diagnosis')
  if (interview || experienced) process.env.VITE_FIELDWARD_INTERVIEW_PORT = await startLocalService('interview')
  process.chdir(web)
  const vitePath = createRequire(path.join(web, 'package.json')).resolve('vite')
  const {createServer} = await import(pathToFileURL(vitePath))
  vite = await createServer({ root: web, server: {host: '127.0.0.1', port: 0, hmr: false}, logLevel: 'error' })
  await vite.listen()
  const base = `http://127.0.0.1:${vite.httpServer.address().port}`
  const chromePath = process.env.CHROME_PATH || (process.platform === 'darwin' ? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' : 'chromium')
  const proxyFlags = []
  if (experienced) {
    // Keep the source link local even if Chrome starts connecting before CDP pauses the popup.
    blockingProxy = createTcpServer(socket => socket.destroy())
    blockingProxy.listen(0,'127.0.0.1')
    await once(blockingProxy,'listening')
    proxyFlags.push('--proxy-server=http://127.0.0.1:' + blockingProxy.address().port,
      '--proxy-bypass-list=127.0.0.1;localhost','--host-resolver-rules=MAP jobs.lever.co ~NOTFOUND')
  }
  chrome = spawn(chromePath, ['--headless=new', '--remote-debugging-pipe', '--disable-background-networking',
    '--no-first-run', '--no-default-browser-check', '--autoplay-policy=no-user-gesture-required',
    ...proxyFlags,
    ...(referenceCamera ? ['--enable-unsafe-swiftshader','--use-file-for-fake-video-capture='+referenceCamera] : []),
    '--use-fake-device-for-media-stream', ...(videoCall || learning ? [] : ['--use-fake-ui-for-media-stream']), '--user-data-dir=' + path.join(temp, 'chrome')],
    {stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe']})
  await once(chrome, 'spawn')
  const browser = devTools(chrome)
  await browser.attach()
  if (['learning','direction-chat','video-diagnosis-mobile'].includes(scenario)) await browser.call('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:2,mobile:true})
  const mobile = process.env.FIELDWARD_TEST_MOBILE === '1'
  if (mobile) {
    await browser.call('Emulation.setDeviceMetricsOverride', {width:390,height:844,deviceScaleFactor:3,mobile:true})
    await browser.call('Emulation.setTouchEmulationEnabled', {enabled:true,maxTouchPoints:5})
  }
  const evaluate = browser.evaluate
  async function checkMobilePage(label) {
    if (!mobile) return
    const layout = await evaluate(`({width:document.documentElement.clientWidth,content:document.documentElement.scrollWidth,touch:navigator.maxTouchPoints})`)
    assert.equal(layout.width,390,label)
    assert.ok(layout.touch > 0 && layout.content <= layout.width + 1,label + ' ' + JSON.stringify(layout))
  }
  await browser.call('Page.navigate', {url: base + '/login'})
  await until('login form', () => evaluate(`!!document.querySelector('#password')`))
  await checkMobilePage('login')
  if (beginner || experienced || learning) await registerStudent({evaluate, until}, email, password)
  await evaluate(`(() => {
    const capture = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    window.capturedTracks = [];
    window.sampledCameraFrames = 0;
    if (${videoCall}) {
      const draw=CanvasRenderingContext2D.prototype.drawImage;
      CanvasRenderingContext2D.prototype.drawImage=function(source,...args) {
        if (source instanceof HTMLVideoElement && source.srcObject?.getVideoTracks().some(t=>t.readyState==='live')) window.sampledCameraFrames++;
        return draw.call(this,source,...args);
      };
    }
    navigator.mediaDevices.getUserMedia = async options => {
      const stream = await capture(options); window.capturedTracks.push(...stream.getTracks()); return stream;
    };
  })()`)
  for (const [selector, value] of [['#email', email], ['#password', password]]) {
    await evaluate(`{ const field = document.querySelector(${JSON.stringify(selector)}); field.value = ${JSON.stringify(value)}; field.dispatchEvent(new Event('input', {bubbles:true})); }`)
  }
  await evaluate(`document.querySelector('button[type="submit"]').click()`)
  const driver = {...browser, until, expectedSource}
  if (learning) {
    await (await import('./topic-learning.mjs')).exerciseTopicLearning(driver)
    return
  }
  if (experienced) await experienced.enterExperiencedJourney(driver,upload)
  if (beginner) await beginner.enterBeginnerJourney({evaluate, until})
  await until('authenticated student workspace', () => evaluate(`location.pathname === '/workspace' && document.body.innerText.includes('学生工作台')`))
  await checkMobilePage('workspace')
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
  if (videoCall) {
    await until('visible mode choice', () => evaluate(`!!document.querySelector('input[value="VIDEO"]')?.getClientRects().length && !!document.querySelector('input[value="PHONE"]:checked')`))
    await evaluate(`document.querySelector('input[value="VIDEO"]').click()`)
    const camera = setting => browser.call('Browser.setPermission',{permission:{name:'camera'},setting,origin:base},null)
    await browser.call('Browser.setPermission',{permission:{name:'microphone'},setting:'granted',origin:base},null)
    await camera('denied')
    await clickButton(interview ? '开始模拟面试' : diagnosisStart)
    await until('denied camera and cancelled reservation', () => evaluate(`capturedTracks.length === 0 && sampledCameraFrames === 0 &&
      document.querySelector('main [role="status"]')?.textContent.includes('设备权限') &&
      performance.getEntriesByType('resource').some(entry => entry.name.endsWith('/cancel'))`))
    await camera('granted')
  }
  if (videoDiagnosis) {
    await clickButton(diagnosisStart)
    await waitForFrame('Received','opened')
    await until('microphone ready', () => evaluate(`document.querySelector('main [role="status"]')?.textContent.includes('已连接')`))
    await clickButton('断开')
    await until('released devices after explicit disconnect', () => evaluate(`sampledCameraFrames===1 &&
      capturedTracks.length===2 && capturedTracks.every(t=>t.readyState==='ended')`))
  }
  async function performCall(interview, title) {
    const opened = browser.frames.get('Network.webSocketFrameReceived/opened') || 0
    const completed = browser.frames.get('Network.webSocketFrameReceived/completed') || 0
    const turnsBefore = browser.frames.get('Network.webSocketFrameReceived/turn_complete') || 0
    const chunksBefore = browser.frames.get('Network.webSocketFrameSent/pcm_chunk') || 0
    await checkMobilePage('call setup')
    const tracksBefore = await evaluate('capturedTracks.length')
    const samplesBefore = await evaluate('sampledCameraFrames')
    await clickButton(interview ? '开始模拟面试' : diagnosisStart)
    await waitForFrame('Received', 'opened', opened + 1)
    if (videoCall) await until('single local camera sample and released video track', () => evaluate(`sampledCameraFrames===${samplesBefore + 1} && capturedTracks.slice(${tracksBefore}).some(t=>t.kind==='video' && t.readyState==='ended')`))
    await clickButton('开始说话')
    await waitForFrame('Sent', 'pcm_chunk', chunksBefore + 3)
    await clickButton('结束说话')
    await waitForFrame('Received', 'turn_complete', turnsBefore + 1)
    if (interview) {
      await until('visible follow-up', () => evaluate(`[...document.querySelectorAll('main p')].some(p => p.textContent.startsWith('追问：'))`))
      const chunks = browser.frames.get('Network.webSocketFrameSent/pcm_chunk')
      await clickButton('开始说话')
      await waitForFrame('Sent', 'pcm_chunk', chunks + 3)
      await clickButton('结束说话')
      await waitForFrame('Received','turn_complete',turnsBefore + 2)
    }
    await clickButton(interview ? '完成面试' : '完成诊断')
    await waitForFrame('Received', 'completed', completed + 1)
    if (interview) {
      await until('saved report with job title', () => evaluate(`location.pathname === '/workspace/interview-reports' && document.querySelector('article h2')?.textContent === ${JSON.stringify(title)} && document.querySelectorAll('article section').length === 2 && document.body.innerText.includes('回答要点')`))
      if (videoInterview) assert(await evaluate(`document.querySelector('article').innerText.includes('画面建议（单帧亮度）') && document.querySelector('article').innerText.includes(${JSON.stringify(expectedFraming)})`))
      await clickButton('在旁聊中复习')
      await until('topic review conversation', () => evaluate(`location.pathname === '/workspace' && new URLSearchParams(location.search).has('side') && document.body.innerText.includes('面经复习')`))
    } else await until('visible diagnosis completion', () => evaluate(`document.querySelector('main [role="status"]')?.textContent.includes('诊断报告已完成')`))
    const expectedKinds = videoCall ? ['audio','video'] : ['audio']
    await until('released selected devices', () => evaluate(`capturedTracks.every(t=>t.readyState==='ended') &&
      JSON.stringify(capturedTracks.slice(${tracksBefore}).map(t=>t.kind).sort())===${JSON.stringify(JSON.stringify(expectedKinds))}`))
  }
  if (scenario === 'paused-diagnosis') {
    const {exercisePausedDiagnosis} = await import('./paused-diagnosis.mjs')
    await exercisePausedDiagnosis({evaluate, until, clickButton, waitForFrame, frames: browser.frames, email, password, otherEmail: process.env.FIELDWARD_OTHER_TEST_EMAIL})
  } else await performCall(interview, '后端实习合成岗位')
  if (videoDiagnosis) {
    await until('dedicated report link', () => evaluate(`(() => {const link=[...document.querySelectorAll('main a')].find(a=>a.textContent.includes('查看诊断报告')); if(link) link.click(); return !!link})()`))
    await until('lighting in direction report', () => evaluate(`document.querySelector('main h1')?.textContent==='方向诊断报告' &&
      document.querySelector('[aria-label="诊断报告"]')?.textContent.includes('单帧亮度') && document.querySelector('[aria-label="诊断报告"]').textContent.includes(${JSON.stringify(expectedFraming)}) && document.body.innerText.includes('待验证')`))
  }
  if (experienced) {
    await experienced.openJobInterview(driver)
    await performCall(true, '合成数据分析实习')
    await experienced.checkUpdatedResume(driver,upload,temp)
  }
  if (beginner) await beginner.finishBeginnerJourney({evaluate, until})
  if (scenario === 'direction-chat') await (await import('./direction-chat.mjs')).exerciseDirectionChat(driver)
  await checkMobilePage('final ' + scenario)
  if (scenario === 'beginner') {
    const {checkReturningMentor} = await import('./returning-mentor.mjs')
    await checkReturningMentor(driver,email,password)
  }
}

try {
  await runJourney()
  console.log(scenario + ' student browser journey passed.')
} finally {
  try { await terminate(chrome) }
  finally {
    try { blockingProxy?.close(); await vite?.close() }
    finally { await Promise.all(children.map(child => terminate(child))); await rm(temp, {recursive: true, force: true}) }
  }
}
