// Opt-in signed-in Chrome measurement driven by JobRefreshLatencyIT on an isolated database.
import assert from 'node:assert/strict'
import {withSignedInChrome} from './signed-in-chrome.mjs'

function readPage() {
  const cards = [...document.querySelectorAll('main > article')]
  const rows = cards.filter(card => /^Fixture (A|B) Intern$/.test(card.querySelector('h2')?.innerText)).map(card => {
    const blocks = [...card.querySelectorAll('p')].filter(p => p.checkVisibility())
    const score = blocks.map(p => p.innerText).join('\n').match(/AI 识别要求的证据覆盖率估算：(\d+)%/)
    const supported = blocks.filter(p => p.innerText.includes('AI 关联通过证据'))
      .map(p => [p.innerText.split(' · ')[0],Number(p.querySelector('a')?.innerText.trim())])
    return {title:card.querySelector('h2')?.innerText.replace(/ Intern$/,''), requirements:card.querySelector('p[style*="white-space"]')?.innerText.trim(), score:score ? Number(score[1]) : null, supported}
  })
  const reads = performance.getEntriesByType('resource').filter(entry => new URL(entry.name).pathname==='/api/jobs/matches').length
  return {rows,reads,count:cards.length,document:performance.timeOrigin}
}

await withSignedInChrome(async ({browser,base,until}) => {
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
  assert.equal(baseline.count,8)
  process.stdout.write('baseline\n')
  await until('new source text and invalidated old score', async () => {
    const state = await snapshot()
    const edit = state.rows.find(row => row.title === 'Fixture A')
    if (state.reads <= baseline.reads || edit?.requirements !== 'Python') return false
    assert.equal(state.document,baseline.document)
    assert.ok(edit.score === null || edit.score === 0)
    process.stderr.write('job-refresh-browser first-current-card score=' + (edit.score ?? 'pending') + '\n')
    return true
  })
  process.stdout.write('hidden\n')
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

  // Exercise read-only cached findings after all latency measurements are complete.
  await browser.evaluate(`{
    const request = window.fetch.bind(window)
    window.fetch = (input, init) => {
      const pathname = new URL(input instanceof Request ? input.url : input, location.href).pathname
      if (pathname === '/api/jobs/personal-analysis/options') {
        window.observedOptions = window.fixtureOptions
        return Promise.resolve(window.observedOptions === 'zero'
          ? Response.json({dailyLimit:0,globalDailyLimit:0,pointsPerAnalysis:0})
          : new Response(null,{status:503}))
      }
      return request(input,init)
    }
  }`)
  const supported = {}
  for (const scenario of ['zero','unavailable']) {
    await browser.evaluate(`window.fixtureOptions=${JSON.stringify(scenario)}; document.querySelector('article a[href^="/workspace/interview?"]').click()`)
    await until('interview setup', () => browser.evaluate('location.pathname === "/workspace/interview" && !document.querySelector(".jobs-page")'))
    await browser.evaluate('history.back()')
    await until('options '+scenario, async () => (await browser.evaluate('window.observedOptions')) === scenario)
    const cached = await visible('cached scores '+scenario,[['Fixture A',100],['Fixture B',50]])
    supported[scenario] = cached.rows.map(row => row.supported)
  }
  const expected = [[['Python',first]],[['Python',first]]]
  assert.deepEqual(supported, {zero:expected,unavailable:expected}, 'cached scores must retain their supporting evidence')
})
