export function actions({ evaluate, until }) {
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

export async function registerStudent(driver, email, password) {
  const {click, fill} = actions(driver)
  await click('main a', '注册学生账号')
  await fill('#display-name', '合成学生')
  await fill('#email', email)
  await fill('#password', password)
  await click('button[type="submit"]', '注册')
  await driver.until('registration returned to login', () => driver.evaluate("location.pathname === '/login' && !!document.querySelector('#password')"))
}

export async function verifySql(driver) {
  const {click, fill, visible} = actions(driver)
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
}
