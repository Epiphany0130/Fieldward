import assert from 'node:assert/strict'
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
  await visible('h1', '简历初评')
  await click('main a', '自由选择知识点')
  await visible('h1', '方向基础课程')
  await visible('.topics h2', 'SQL')
  await driver.until('no personal route or report before diagnosis', () => driver.evaluate(
    "!document.querySelector('a[href*=diagnosis-reports]') && !document.querySelector('main').innerText.includes('推荐顺序会结合最新核验结果调整')"))
  await click('main a', '返回工作台')
}

export async function finishBeginnerJourney(driver) {
  const {click, fill, visible} = actions(driver)
  await click('main a', '查看诊断报告与个人学习路线')
  await visible('h1', '方向诊断报告')
  await visible('[aria-label="诊断报告"]', '本地合成诊断已完成')
  await visible('[aria-label="诊断报告"]', '本地实验未评价能力')
  await visible('[aria-label="诊断报告"]', '待验证能力')
  await visible('[aria-label="诊断报告"]', 'SQL')
  await visible('[aria-label="诊断报告"]', '未评估')
  await visible('[aria-label="诊断报告"]', '建议学习任务')
  await driver.until('the report has suggested study tasks', () => driver.evaluate(
    "Boolean(document.querySelector('[aria-label=诊断报告] ol li')?.textContent.trim())"))
  await click('main a', '进入个人学习路线')
  await visible('h1', '个人学习路线')
  await click('main a', '返回工作台')
  await click('main a', '方向课程与诊断结果')
  await click('main a', '查看最近一次诊断报告')
  await visible('[aria-label="诊断报告"]', '本地合成诊断已完成')
  await click('main a', '返回工作台')
  await click('main a', '查看简历初评')
  await click('main a', '自由选择知识点')
  await click('main a', '查看最近一次诊断报告')
  await visible('[aria-label="诊断报告"]', '本地合成诊断已完成')
  await click('main a', '进入个人学习路线')
  await verifySql(driver)
  await click('main a', '返回工作台')
  await visible('main a', '开始方向诊断')
  const linksSeparated = await driver.evaluate(`(() => {
    const links = [...document.querySelectorAll('main a')];
    const rect = text => links.find(a => a.textContent.trim() === text).getBoundingClientRect();
    const diagnosis = rect('开始方向诊断'), credits = rect('我的积分');
    return credits.left - diagnosis.right >= 8 || credits.top - diagnosis.bottom >= 8;
  })()`)
  await click('main a', '浏览岗位')
  for (const [job, score] of [['合成数据实习', '100%'], ['合成后端实习', '50%']]) {
    await driver.until(job + ' evidence coverage', () => driver.evaluate(`[...document.querySelectorAll('article')].some(row =>
      row.querySelector('h2')?.innerText === ${JSON.stringify(job)}
      && row.innerText.includes(${JSON.stringify('证据覆盖率估算：' + score)}) && !!row.querySelector('a[href^="/api/jobs/personal-analysis/evidence/"]'))`), 35000)
  }
  const issues = await driver.evaluate(`(() => {
    const cards = [...document.querySelectorAll('main article')].filter(card => card.querySelector('h2'));
    const issues = cards.filter(card => /证据覆盖率估算：\\d+%/.test(card.innerText) && /无法计算(匹配度|覆盖率)/.test(card.innerText))
      .map(card => card.querySelector('h2').innerText + ' 同时显示分数和无法计算');
    if (window.innerWidth <= 680) {
      const [a,b] = cards.map(card => card.getBoundingClientRect());
      if (a.left < 12 || window.innerWidth - a.right < 12) issues.push('岗位卡片两侧缺少页边距');
      if (b.top - a.bottom < 8) issues.push('岗位卡片相邻且没有间距');
    }
    return issues;
  })()`)
  if (!linksSeparated) issues.push('方向诊断和我的积分链接之间没有触摸间距')
  assert.deepEqual(issues, [])
}
