import assert from 'node:assert/strict'
import {mkdir, readFile} from 'node:fs/promises'
import path from 'node:path'
import {actions, verifySql} from './student-browser-actions.mjs'

const jobTitle = '合成数据分析实习'
const project = 'Campus library project'

async function selectResumeVersion(driver, version, timeout) {
  await driver.until('resume version ' + version, () => driver.evaluate(`(() => {
    const field = document.querySelector('main > label select');
    const value = ${JSON.stringify(String(version))};
    if (!field || ![...field.options].some(option => option.value === value)) return false;
    field.value = value;
    field.dispatchEvent(new Event('change', {bubbles:true}));
    return true;
  })()`), timeout)
}
export async function enterExperiencedJourney(driver, upload) {
  const {click, visible} = actions(driver)
  await click('main a', '上传已有简历')
  await visible('h1', '上传已有简历')
  const {root} = await driver.call('DOM.getDocument')
  const {nodeId} = await driver.call('DOM.querySelector', {nodeId:root.nodeId, selector:'input[type="file"]'})
  await driver.call('DOM.setFileInputFiles', {nodeId, files:[upload]})
  await visible('.upload-file', path.basename(upload))
  await click('button', '上传并使用')
  await click('main a', '查看简历')
  await visible('.original-extracted', project)
  await click('button', '转换为可编辑简历')
  await visible('main', '已将原件正文放入')
  await click('main a', '学生工作台')
  await click('input[name="career-direction"][value="java-backend"]')
  await click('button', '确认方向并分析')
  await visible('main', '自由选择知识点')
  await click('main a', '返回工作台')
}

export async function openJobInterview(driver) {
  const {click, visible} = actions(driver)
  await click('main a', '返回工作台')
  await click('main a', '浏览岗位')
  await visible('article h2', jobTitle)
  // Click only inside the requested listing even if another test also seeded a job.
  const inJob = (selector, text) => driver.until(text, () => driver.evaluate(`(() => {
    const card = [...document.querySelectorAll('article')].find(row => row.querySelector('h2')?.innerText === ${JSON.stringify(jobTitle)});
    const control = [...(card?.querySelectorAll(${JSON.stringify(selector)}) || [])].find(item => item.innerText.trim() === ${JSON.stringify(text)});
    if (control) control.click();
    return !!control;
  })()`))
  await inJob('button', '收藏')
  await visible('article', '取消收藏')
  await selectResumeVersion(driver,1)
  await click('main a', '查看或导出所选简历')
  await visible('.original-extracted', project)
  await driver.call('Page.getNavigationHistory').then(history => driver.call('Page.navigateToHistoryEntry', {entryId:history.entries[history.currentIndex - 1].id}))
  await visible('article', '取消收藏')
  await selectResumeVersion(driver,1)
  assert.match(await driver.evaluate("[...document.querySelectorAll('a')].find(link => link.innerText.includes('查看或导出所选简历'))?.href"), /version=1$/)
  await driver.blockExternalPopups()
  await inJob('a', '查看来源并投递')
  await driver.until('blocked source tab', () => driver.blockedPopup())
  const requested = driver.blockedPopup()
  assert.equal(requested, driver.expectedSource)
  await inJob('a', '针对这个岗位准备模拟面试')
  await visible('h1', '准备模拟面试')
  await driver.until('job and editable resume selected', () => driver.evaluate(`document.querySelector('.interview-setup > label select')?.value === '2'
    && [...document.querySelectorAll('fieldset select option:checked')].some(option => option.textContent.includes('${jobTitle}'))`))
}

export async function checkUpdatedResume(driver, upload, temp) {
  const {click, visible} = actions(driver)
  await click('main a', '查看匹配与学习路线')
  await click('main a', '自由选择知识点')
  await verifySql(driver)
  await click('main a', '返回工作台')
  await click('main a', '浏览岗位')
  await selectResumeVersion(driver,3,35000)
  await click('main a', '查看或导出所选简历')
  await visible('.final-header', '第 3 版')
  await visible('.final-paper', project)
  await visible('.paper-skills', 'SQL')
  await click('main a', '上一版')
  await visible('.final-header', '第 2 版')
  await click('main a', '上一版')
  await visible('.original-extracted', project)
  const downloadPath = path.join(temp,'downloads')
  await mkdir(downloadPath)
  await driver.call('Browser.setDownloadBehavior',{behavior:'allow', downloadPath})
  await click('main a', '下载原件')
  const downloaded = await driver.until('completed original download', async () => {
    try { return await readFile(path.join(downloadPath,path.basename(upload))) }
    catch (error) { if (error.code === 'ENOENT') return false; throw error }
  })
  assert.deepEqual(downloaded, await readFile(upload))
}
