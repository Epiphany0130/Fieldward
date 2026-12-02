import assert from 'node:assert/strict'
import {readFile} from 'node:fs/promises'
import {withSignedInChrome} from './signed-in-chrome.mjs'
import {actions} from './student-browser-actions.mjs'

const documentBytes = (await readFile(process.argv[4])).toString('base64')
await withSignedInChrome(async ({browser,base,until}) => {
  const {click,fill,visible} = actions({evaluate:browser.evaluate,until})
  await browser.navigate(base+'/resume/upload')
  await visible('h1','上传已有简历')
  await browser.evaluate(`(() => {
    const file = new File([Uint8Array.from(atob(${JSON.stringify(documentBytes)}), c => c.charCodeAt(0))],
      'portfolio.docx',{type:'application/vnd.openxmlformats-officedocument.wordprocessingml.document'})
    const data = new DataTransfer()
    data.items.add(file)
    const field=document.querySelector('input[type=file]')
    field.files=data.files
    field.dispatchEvent(new Event('change',{bubbles:true}))
  })()`)
  await click('button','上传并使用')
  await click('input[name=career-direction][value=java-backend]')
  await click('button','确认方向并分析')
  await visible('h1','简历初评')
  await click('main a','返回工作台')
  await click('main a','开始方向诊断')
  await visible('main','portfolio.docx')
  if (process.platform==='darwin') {
    await browser.evaluate(`(() => {
      Object.defineProperty(window.speechSynthesis,'getVoices',{value:()=>[]})
      document.addEventListener('playing',event=>{
        if (event.target.matches('audio[aria-label="问题朗读"]')) window.heardLocalQuestion=true
      },true)
    })()`)
  }
  await click('.consent input')
  await click('button','开始电话诊断')
  await visible('main','Nebula Library')
  if (process.platform==='darwin') {
    await until('host Chinese audio loaded',() => browser.evaluate("document.querySelector('audio')?.src.startsWith('blob:')"))
    await browser.evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('朗读问题')).click()",true)
    await until('actual Chrome playback of host WAV',() => browser.evaluate("window.heardLocalQuestion && document.querySelector('audio').currentTime>0"))
  }
  async function answer(text) {
    await click('button','输入回答要点')
    await fill('textarea',text)
    await click('button','提交要点')
  }
  await answer('我们设计了组合索引。')
  await visible('main','你怎样确认查询使用了组合索引')
  assert.ok(!await browser.evaluate("document.querySelector('main').innerText.includes('需要具体的验证结果')"))
  await click('button','暂停诊断')
  await browser.navigate(base+'/workspace/diagnosis')
  await visible('main','已保存 1 轮')
  await click('.consent input')
  await click('button','继续电话诊断')
  await visible('main','你怎样确认查询使用了组合索引')
  await answer('还没有检查执行计划。')
  await click('main a','查看诊断报告与个人学习路线')
  await visible('main','第2轮要点「执行计划」')
  await visible('main','未评估')
  await click('main a','进入个人学习路线')
  await visible('h1','个人学习路线')
  await browser.navigate(base+'/workspace/diagnosis')
  await visible('main a','查看诊断报告与个人学习路线')
})
