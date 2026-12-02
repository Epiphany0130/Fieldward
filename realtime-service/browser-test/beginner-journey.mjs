// Shared product driver handles login, the synthetic microphone and the diagnosis turn.
function actions({ evaluate, until }) {
  const click = (selector, text = '') => until(text || selector, () => evaluate(`(() => {
    const element = [...document.querySelectorAll(${JSON.stringify(selector)})].find(item =>
      !item.disabled && item.getClientRects().length && item.textContent.trim().includes(${JSON.stringify(text)}));
    if (element) element.click();
    return !!element;
  })()`))
  const fill = (selector, value) => until(selector, () => evaluate(`(() => {
    const field = document.querySelector(${JSON.stringify(selector)});
    if (!field || field.disabled || !field.getClientRects().length) return false;
    field.value = ${JSON.stringify(value)};
    field.dispatchEvent(new Event('input', {bubbles:true}));
    return true;
  })()`))
  const visible = (selector, text) => until(text, () => evaluate(`[...document.querySelectorAll(${JSON.stringify(selector)})].some(item =>
    item.getClientRects().length && item.innerText.includes(${JSON.stringify(text)}))`))
  return {click, fill, visible}
}

export async function registerBeginner(driver, email, password) {
  const {click, fill} = actions(driver)
  await click('main a', '注册学生账号')
  await fill('#display-name', '合成学生')
  await fill('#email', email)
  await fill('#password', password)
  await click('button[type="submit"]', '注册')
  await driver.until('registration returned to login', () => driver.evaluate("location.pathname === '/login' && !!document.querySelector('#password')"))
}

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
  await visible('.topics h2', 'SQL')
  await driver.until('independent SQL verification', () => driver.evaluate(`(() => {
    const topic = [...document.querySelectorAll('.topics li')].find(item => item.querySelector('h2')?.textContent.includes('SQL'));
    if (!topic?.innerText.includes('尚待核验')) return false;
    const button = [...topic.querySelectorAll('button')].find(item => item.textContent.trim() === '独立核验' && !item.disabled);
    if (button) button.click();
    return !!button;
  })()`))
  await visible('section[aria-label="独立核验"]', '统计 students 表行数')
  await fill('section[aria-label="独立核验"] textarea', 'SELECT COUNT(*) FROM students')
  await click('button', '提交核验')
  await visible('section[aria-label="独立核验"]', '核验通过')
  await click('main a', '返回工作台')
  await click('main a', '浏览岗位')
  for (const [job, score] of [['合成数据实习', '100%'], ['合成后端实习', '50%']]) {
    await driver.until(job + ' evidence coverage', () => driver.evaluate(`[...document.querySelectorAll('article')].some(row =>
      row.querySelector('h2')?.innerText === ${JSON.stringify(job)}
      && row.innerText.includes(${JSON.stringify('证据覆盖率估算：' + score)}) && !!row.querySelector('a[href^="/api/jobs/personal-analysis/evidence/"]'))`), 35000)
  }
}
