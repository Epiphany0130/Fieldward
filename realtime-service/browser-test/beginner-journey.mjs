import {actions, verifySql} from './student-browser-actions.mjs'

export async function enterBeginnerJourney(driver) {
  const {click, fill, visible} = actions(driver)
  await fill('#resume-name', '合成学生')
  await click('button', '去填写学校')
  await fill('#resume-school', '合成大学')
  await click('button', '创建简历')
  await click('button', '开始探索与通用学习')
  await visible('main', '你最近对什么技术或问题感兴趣')
  await fill('#side-title', 'SQL 入门')
  await click('button', '创建旁聊')
  await visible('#conversation-title', 'SQL 入门')
  await fill('.composer textarea', 'SQL 如何统计行数？')
  await click('button', '发送消息')
  await visible('main', 'COUNT(*) 可以统计行数')
  await click('main a', '浏览岗位')
  await driver.until('both jobs gated before diagnosis', () => driver.evaluate(`(() => {
    const jobs = [...document.querySelectorAll('article')];
    const titles = jobs.map(job => job.querySelector('h2')?.innerText);
    return ['合成数据实习', '合成后端实习'].every(title => titles.includes(title))
      && jobs.every(job => job.innerText.includes('完成首次诊断后查看能力证据覆盖率')
      && !/\\d+%/.test(job.innerText));
  })()`))
  await click('main a', '返回工作台')
  await click('main a', '选择求职方向')
  await click('input[name="career-direction"][value="java-backend"]')
  await click('button', '确认方向并分析')
  await visible('h1', '匹配分析与学习路线')
  await click('main a', '返回工作台')
}

export async function finishBeginnerJourney(driver) {
  const {click, fill, visible} = actions(driver)
  await click('main a', '返回工作台')
  await click('main a', '查看匹配与学习路线')
  await click('main a', '自由选择知识点')
  await verifySql(driver)
  await click('main a', '返回工作台')
  await click('main a', '浏览岗位')
  for (const [job, score] of [['合成数据实习', '100%'], ['合成后端实习', '50%']]) {
    await driver.until(job + ' evidence coverage', () => driver.evaluate(`[...document.querySelectorAll('article')].some(row =>
      row.querySelector('h2')?.innerText === ${JSON.stringify(job)}
      && row.innerText.includes(${JSON.stringify('证据覆盖率估算：' + score)}) && !!row.querySelector('a[href^="/api/jobs/personal-analysis/evidence/"]'))`), 35000)
  }
}
