import assert from 'node:assert/strict'
import {withSignedInChrome} from './signed-in-chrome.mjs'
import {actions} from './student-browser-actions.mjs'

await withSignedInChrome(async ({browser,base,until}) => {
  const evaluate=expression=>browser.evaluate(expression)
  const {click,visible,fill}=actions({evaluate,until})
  const job=process.env.FIELDWARD_TEST_JOB
  const secondEmail=process.env.FIELDWARD_OTHER_EMAIL, secondPassword=process.env.FIELDWARD_OTHER_PASSWORD
  await browser.navigate(base+'/workspace/interview?jobVersion='+encodeURIComponent(job))
  await visible('main','测试账务岗位')
  await click('button','开始模拟面试')
  await visible('main','切流项目中你如何核对交易？')
  const send=async points => {
    await click('main button','输入回答要点')
    await fill('main textarea',points)
    await click('main button','提交')
  }
  await send('逐日核对总额')
  await visible('main','逐日总额相等时如何找出错行？')
  await browser.navigate(base+'/workspace/interview')
  await visible('main','逐日总额相等时如何找出错行？')
  await send('按交易号连接明细')
  await visible('main','两轮练习已完成')
  await visible('article','可以加入重复交易号测试')
  await click('main a','我的面经')
  await visible('article','逐日核对总额')
  const id=await evaluate("fetch('/api/interview-reports').then(r=>r.json()).then(reports=>reports[0].sessionId)")
  await click('.topic button','在旁聊中复习')
  await until('saved topic chat',()=>evaluate("location.pathname==='/workspace' && location.search.includes('side=')"))
  await browser.navigate(base+'/workspace/interview?directionId=java-backend')
  await visible('main','简历版本')
  await until('select old version',()=>evaluate(`(() => {
      const select=document.querySelector('main select');
      if(!select || select.disabled || ![...select.options].some(o=>o.value==='1')) return false;
      select.value='1'; select.dispatchEvent(new Event('change',{bubbles:true})); return true;
    })()`))
  await click('button','开始模拟面试')
  await visible('main','图书检索如何设计查询？')
  await click('button','结束本次练习')
  await visible('main','已结算积分')
  await click('header button','退出登录')
  await fill('#email',secondEmail)
  await fill('#password',secondPassword)
  await click('button[type=submit]','登录')
  await until('other student session',()=>evaluate("['/workspace','/resume/edit'].includes(location.pathname)"))
  await browser.navigate(base+'/workspace/interview-reports')
  await visible('main','还没有保存的面经')
  assert.equal(await evaluate('fetch('+JSON.stringify('/api/interview-reports/'+id)+').then(r=>r.status)'),404)
})
