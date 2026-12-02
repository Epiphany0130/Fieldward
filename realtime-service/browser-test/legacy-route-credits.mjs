import assert from 'node:assert/strict'
import {actions} from './student-browser-actions.mjs'
import {withSignedInChrome} from './signed-in-chrome.mjs'

const phase = process.argv[4]
assert(['original','updated'].includes(phase))
const job = process.env.FIELDWARD_FIXTURE_JOB
assert(job)
await withSignedInChrome(async ({browser,until}) => {
  const {click,fill,visible} = actions({evaluate:browser.evaluate,until})
  await visible('main h1','学生工作台')
  if (phase === 'original') {
    await click('main a','我的积分')
    await visible('h2','剩余 0 积分')
    await click('main a','返回工作台')
    await fill('.composer textarea','请给我一道新的查询练习题。')
    await click('.composer button[type=submit]','发送')
    await visible('[role=alert]','积分不足')
  }
  await click('main a','浏览岗位')
  const row = `[...document.querySelectorAll('main > article')].find(row=>row.querySelector('h2')?.textContent.trim()===${JSON.stringify(job)})`
  await visible('article h2',job)
  if (phase === 'original') {
    await browser.evaluate(`{const select=${row}.querySelector('select');select.value='APPLIED';select.dispatchEvent(new Event('change',{bubbles:true}))}`)
    await until('saved application',()=>browser.evaluate(`performance.getEntriesByType('resource').some(e=>new URL(e.name).pathname.endsWith('/progress') && e.responseStatus===200) && ${row}?.querySelector('select')?.value==='APPLIED'`))
  } else {
    await until('application survived a new login with zero credits',()=>browser.evaluate(`${row}?.querySelector('select')?.value==='APPLIED'`))
  }
  await click('main a','返回工作台')
  await click('main a','查看简历初评')
  await visible('main','旧简历中的查询练习')
  await click('main a','自由选择知识点')
  await visible('.topics h2',phase === 'original' ? '原版查询课程' : '新版查询课程')
  await visible('.topics',phase === 'original' ? '旧课程目标' : '新课程目标')
  await click('.topics summary','质疑已有判断')
  await visible('.topics details','LEGACY_ASSESSMENT · PENDING')
  if (phase === 'updated') assert.equal(await browser.evaluate("document.querySelector('.topics').innerText.includes('原版查询课程')"),false)
})
