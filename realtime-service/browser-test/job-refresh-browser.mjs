// Opt-in signed-in Chrome measurement driven by JobRefreshLatencyIT on an isolated database.
import assert from 'node:assert/strict'
import {spawn} from 'node:child_process'
import {once} from 'node:events'
import {mkdtemp, rm} from 'node:fs/promises'
import {createRequire} from 'node:module'
import {tmpdir} from 'node:os'
import path from 'node:path'
import {setTimeout as sleep} from 'node:timers/promises'
import {pathToFileURL} from 'node:url'
import {terminate} from './pcm-e2e-checks.js'

const [web, port] = process.argv.slice(2)
const {FIELDWARD_TEST_EMAIL: email, FIELDWARD_TEST_PASSWORD: password} = process.env
assert(web && email && password && /^[1-9]\d{0,4}$/.test(port))
delete process.env.FIELDWARD_TEST_EMAIL
delete process.env.FIELDWARD_TEST_PASSWORD
process.env.FIELDWARD_API_PORT = port
const temp = await mkdtemp(path.join(tmpdir(),'fieldward-job-browser-'))
let vite, chrome

// Use Chrome's private debugging pipe, with a bounded lifetime for every command.
function cdp(child) {
  const pending = new Map()
  let sequence = 0, buffer = '', sessionId
  child.stdio[4].setEncoding('utf8').on('data', chunk => {
    buffer += chunk
    let end
    while ((end = buffer.indexOf('\0')) !== -1) {
      const {id, error, result} = JSON.parse(buffer.slice(0,end))
      buffer = buffer.slice(end+1)
      const waiting = pending.get(id)
      if (waiting) error ? waiting.reject(Error(error.message)) : waiting.resolve(result)
    }
  })
  async function call(method, params = {}) {
    const id = ++sequence
    let timer
    try {
      return await new Promise((resolve,reject) => {
        pending.set(id,{resolve,reject})
        timer = setTimeout(() => reject(Error('Chrome timed out: '+method)),5000)
        child.stdio[3].write(JSON.stringify({id,method,params,sessionId})+'\0')
      })
    } finally { clearTimeout(timer); pending.delete(id) }
  }
  return {
    async attach() {
      const {targetId} = await call('Target.createTarget',{url:'about:blank'})
      sessionId = (await call('Target.attachToTarget',{targetId,flatten:true})).sessionId
    },
    navigate: url => call('Page.navigate',{url}),
    async evaluate(expression) {
      const result = await call('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true})
      if (result.exceptionDetails) throw Error(result.exceptionDetails.exception?.description || 'Chrome evaluation failed')
      return result.result.value
    },
  }
}

async function until(label,probe,timeout=38000) {
  const end = performance.now()+timeout
  while (performance.now()<end) {
    const result = await probe()
    if (result) return result
    await sleep(75)
  }
  throw Error('Timed out awaiting visible '+label)
}

function readPage() {
  const cards = [...document.querySelectorAll('main > article')]
  const rows = cards.map(card => {
    const blocks = [...card.querySelectorAll('p')].filter(p => p.checkVisibility())
    const score = blocks.map(p => p.innerText).join('\n').match(/AI 识别要求的证据覆盖率估算：(\d+)%/)
    const supported = blocks.filter(p => p.innerText.includes('AI 关联通过证据'))
      .map(p => [p.innerText.split(' · ')[0],Number(p.querySelector('a')?.innerText.trim())])
    return {title:card.querySelector('h2')?.innerText, score:score ? Number(score[1]) : null, supported}
  })
  const reads = performance.getEntriesByType('resource').filter(entry => new URL(entry.name).pathname==='/api/jobs/matches').length
  return {rows,reads,document:performance.timeOrigin}
}

try {
  const {createServer} = await import(pathToFileURL(createRequire(path.join(web,'package.json')).resolve('vite')))
  process.chdir(web)
  vite = await createServer({root:web, cacheDir:path.join(temp,'vite-cache'),logLevel:'silent',
    server:{host:'127.0.0.1',port:0,hmr:false,watch:null}})
  await vite.listen()
  const base = 'http://127.0.0.1:'+vite.httpServer.address().port
  const executable = process.env.CHROME_PATH || (process.platform==='darwin' ? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' : 'chromium')
  chrome = spawn(executable,['--headless=new','--remote-debugging-pipe','--disable-background-networking',
    '--no-first-run','--no-default-browser-check','--user-data-dir='+path.join(temp,'chrome')],{stdio:['ignore','ignore','ignore','pipe','pipe']})
  await once(chrome,'spawn')
  const browser = cdp(chrome)
  await browser.attach()
  await browser.navigate(base+'/login')
  await until('login form',() => browser.evaluate('!!document.querySelector("#password")'))
  for (const [selector,value] of [['#email', email],['#password', password]]) {
    await browser.evaluate(`{const f=document.querySelector(${JSON.stringify(selector)}); f.value=${JSON.stringify(value)}; f.dispatchEvent(new Event('input',{bubbles:true}))}`)
  }
  await browser.evaluate('document.querySelector("button[type=submit]").click()')
  await until('student session', () => browser.evaluate("['/workspace','/resume/edit'].includes(location.pathname)"))
  await browser.navigate(base+'/workspace/jobs')
  const snapshot = () => browser.evaluate('('+readPage.toString()+')()')
  async function visible(label, expected, matchesEvidence = () => true) {
    return until(label,async () => {
      const state = await snapshot()
      const ordered = state.rows.map(row => [row.title,row.score])
      return JSON.stringify(ordered)===JSON.stringify(expected) && matchesEvidence(state) && state
    })
  }
  const baseline = await visible('baseline', [['Fixture A',100],['Fixture B',50]],
    ({rows}) => rows.every(row => row.supported.length===1 && row.supported[0][0]==='SQL'))
  process.stdout.write('baseline\n')
  const job = await visible('edited job scores and order',[['Fixture B',50],['Fixture A',0]],
    state => state.reads>baseline.reads && state.rows[0].supported[0]?.[0]==='SQL')
  assert.equal(job.document,baseline.document)
  process.stdout.write('job\n')
  const evidence = await visible('new evidence scores and order',[['Fixture A',100],['Fixture B',50]],
    state => state.reads>job.reads && state.rows.every(row => row.supported.length===1 && row.supported[0][0]==='Python'))
  assert.equal(evidence.document,baseline.document)
  const [first,second] = evidence.rows.map(row => row.supported[0][1])
  assert(first>0 && first===second)
  process.stdout.write('evidence '+first+'\n')
} finally {
  try { await terminate(chrome) }
  finally { await vite?.close(); await rm(temp,{recursive:true,force:true}) }
}
