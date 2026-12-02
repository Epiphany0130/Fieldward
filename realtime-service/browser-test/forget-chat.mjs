import assert from 'node:assert/strict'
import {actions} from './student-browser-actions.mjs'

export async function exerciseForgetChat(driver, restoreAfterPreview = false) {
  const {click, fill, visible} = actions(driver)
  await visible('.turns', '紫藤样本 VioletFixture')
  async function chooseScope() {
    await fill('.composer textarea', '请忘记我的紫藤样本记忆、对话、附件和第2版简历')
    await click('button', '发送消息')
    await visible('.forget-picker', '选择遗忘范围')
    for (const item of ['原始对话 · 紫藤样本 VioletFixture','本轮记忆 · 紫藤样本 VioletFixture',
        '原始对话 · 之前的样本叫什么？','附件 · 紫藤样本.pdf','简历 · 第 2 版']) {
      await click('.forget-picker label', item)
    }
    await click('button', '预览所选范围')
  }
  await chooseScope()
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
  await chooseScope()
  await click('button', '确认遗忘所列资料')
  await visible('.chat-notice', '已清除')
  assert.deepEqual(await sourceStatus(), [404,404,200])
  await visible('.turns', '保留这个橙色样本')
  await driver.until('old history cleared', () => driver.evaluate("!document.body.innerText.includes('VioletFixture')"))
  await driver.evaluate('location.reload()')
  await visible('.turns', '保留这个橙色样本')
  await driver.until('forgotten history stays absent', () => driver.evaluate("!document.body.innerText.includes('VioletFixture')"))
}

export async function exerciseHistoricalUpload(driver, scan) {
  const {click, visible} = actions(driver)
  await visible('.turns', '紫藤样本 VioletFixture')
  const versions = await driver.evaluate(`(async () => {
    const {accountId} = await (await fetch('/api/mentor/materials')).json()
    const csrf = await (await fetch('/api/auth/csrf')).json()
    const files = new FormData()
    files.set('accountId', accountId)
    files.set('requestId', crypto.randomUUID())
    const bytes = Uint8Array.from(atob(${JSON.stringify(scan)}), char => char.charCodeAt(0))
    files.set('file', new Blob([bytes],{type:'application/pdf'}), '旧作品集.pdf')
    const upload = await fetch('/api/resume/upload',{method:'POST',headers:{[csrf.headerName]:csrf.token},body:files})
    if (!upload.ok) throw Error('upload '+upload.status)
    const old = await upload.json()
    const restore = await fetch('/api/resume/restore',{method:'POST',headers:{'Content-Type':'application/json',[csrf.headerName]:csrf.token},
      body:JSON.stringify({accountId,version:3,latestVersion:old.version,draftRevision:0})})
    if (!restore.ok) throw Error('restore '+restore.status)
    return [old.version,(await restore.json()).version]
  })()`, true)
  assert.deepEqual(versions, [4,5])
  const status = () => driver.evaluate(`(async () => Promise.all(['/api/resume/final?version=4',
    '/api/resume/final/original?version=4','/api/resume/final?version=5'].map(async path => (await fetch(path,{cache:'no-store'})).status)))()`, true)
  await click('button', '选择要遗忘的资料')
  await click('.forget-picker label', '简历 · 第 4 版 · 旧作品集.pdf')
  await click('button', '预览所选范围')
  await visible('.chat-notice', '上传原件及提取正文 #4')
  await visible('.chat-notice', '旧作品集.pdf')
  assert.deepEqual(await status(), [200,200,200])
  await click('button', '确认遗忘所列资料')
  await visible('.chat-notice', '已清除')
  assert.deepEqual(await status(), [404,404,200])
}
