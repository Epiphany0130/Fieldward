import assert from 'node:assert/strict'
import {actions} from './student-browser-actions.mjs'

export async function exerciseForgetChat(driver, restoreAfterPreview = false) {
  const {click, fill, visible} = actions(driver)
  await visible('.turns', '紫藤样本 VioletFixture')
  await fill('.composer textarea', '请忘记我的紫藤样本记忆、对话、附件和第2版简历')
  await click('button', '发送消息')
  await visible('.chat-notice', '长期记忆')
  await visible('.chat-notice', '原始对话')
  await visible('.chat-notice', '紫藤样本.pdf')
  await visible('.chat-notice', 'OCR')
  await visible('.chat-notice', '简历版本 #2')
  const file = await driver.evaluate("(async () => (await (await fetch('/api/mentor/materials')).json()).files.items.find(f => f.name === '紫藤样本.pdf').id)()", true)
  const sourceStatus = () => driver.evaluate(`(async () => Promise.all(['/api/mentor/files/'+${JSON.stringify(file)}, '/api/resume/final?version=2', '/api/resume/final?version=3'].map(async path => (await fetch(path,{cache:'no-store'})).status)))()`, true)
  assert.deepEqual(await sourceStatus(), [200,200,200])
  await visible('.turns', '紫藤样本 VioletFixture')
  if (restoreAfterPreview) {
    const status = await driver.evaluate(`(async () => {
      const {accountId} = await (await fetch('/api/mentor/materials')).json()
      const csrf = await (await fetch('/api/auth/csrf')).json()
      const response = await fetch('/api/resume/restore', {method:'POST', headers:{
        'Content-Type':'application/json', [csrf.headerName]:csrf.token},
        body:JSON.stringify({accountId,version:2,latestVersion:3,draftRevision:0})})
      return response.status
    })()`, true)
    assert.equal(status, 200)
    await click('button', '确认遗忘所列资料')
    await visible('.chat-notice', '副本')
    await visible('.turns', '紫藤样本 VioletFixture')
    assert.deepEqual(await sourceStatus(), [200,200,200])
    return
  }
  await click('button', '取消遗忘')
  await visible('.chat-notice', '已取消遗忘')
  assert.deepEqual(await sourceStatus(), [200,200,200])
  await driver.evaluate('location.reload()')
  await visible('.turns', '紫藤样本 VioletFixture')
  await fill('.composer textarea', '请忘记我的紫藤样本记忆、对话、附件和第2版简历')
  await click('button', '发送消息')
  await click('button', '确认遗忘所列资料')
  await visible('.chat-notice', '已清除')
  assert.deepEqual(await sourceStatus(), [404,404,200])
  await visible('.turns', '保留这个橙色样本')
  await driver.until('old history cleared', () => driver.evaluate("!document.body.innerText.includes('VioletFixture')"))
  await driver.evaluate('location.reload()')
  await visible('.turns', '保留这个橙色样本')
  await driver.until('forgotten history stays absent', () => driver.evaluate("!document.body.innerText.includes('VioletFixture')"))
}
