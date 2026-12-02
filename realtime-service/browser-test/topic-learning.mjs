import assert from 'node:assert/strict'
import {actions} from './student-browser-actions.mjs'

export async function exerciseTopicLearning(driver) {
  const {click, fill, visible} = actions(driver)
  const {evaluate, until} = driver
  await fill('#resume-name','合成学生')
  await click('button','去填写学校')
  await fill('#resume-school','合成大学')
  await click('button','创建简历')
  await click('input[name="career-direction"][value="java-backend"]')
  await click('button','确认方向并分析')
  await visible('h1','简历初评')
  await click('main a','自由选择知识点')
  await until('SQL topic thread', () => evaluate(`(() => {
    const topic=[...document.querySelectorAll('.topics li')].find(li=>li.querySelector('h2')?.textContent.includes('SQL'))
    const button=topic && [...topic.querySelectorAll('button')].find(b=>b.textContent.includes('学习这个知识点'))
    button?.click(); return !!button
  })()`))
  await visible('#conversation-title','SQL')
  const thread=await evaluate('location.href')
  await fill('.composer textarea','SQL 如何统计行数？')
  await click('button','发送消息')
  await visible('main','COUNT(*) 可以统计行数')
  assert.equal(await evaluate('window.capturedTracks.length'),0)
  await click('button','电话讲练')
  const origin=await evaluate('location.origin')
  const permission=(name,setting)=>driver.call('Browser.setPermission',{permission:{name},setting,origin},null)
  await permission('microphone','denied')
  await click('button','开始知识点讲练')
  await visible('[aria-label="知识点通话"] [role="status"]','请检查设备权限')
  await permission('microphone','granted')
  await permission('camera','granted')
  for (const mode of ['电话','视频']) {
    await click('button',mode+'讲练')
    await click('button','开始知识点讲练')
    await visible('[aria-label="知识点通话"]','COUNT(*)')
    await click('button','开始回答')
    await until('audio capture',()=>evaluate("window.capturedTracks.some(t=>t.kind==='audio'&&t.readyState==='live')"))
    if (mode==='视频') await until('local preview',()=>evaluate("document.querySelector('video')?.srcObject?.getVideoTracks()[0]?.readyState==='live'"))
    await new Promise(resolve=>setTimeout(resolve,300))
    await click('button','结束回答')
    await visible('[aria-label="知识点通话"]','对照')
    await click('button','保存要点并返回旁聊')
    await visible('.conversation .mentor-markdown','学习要点')
    await until('all media closed',()=>evaluate("window.capturedTracks.every(t=>t.readyState==='ended')"))
    assert.equal(await evaluate('location.href'),thread)
  }
  await visible('.conversation','COUNT(*) 可以统计行数')
}
