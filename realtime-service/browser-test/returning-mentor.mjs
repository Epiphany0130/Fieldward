import {actions} from './student-browser-actions.mjs'

export async function checkReturningMentor(driver, email, password) {
  const {click,fill,visible}=actions(driver)
  await click('main a','返回工作台')
  await fill('#side-title','复习偏好')
  await click('button','创建旁聊')
  await visible('#conversation-title','复习偏好')
  await fill('.composer textarea','我喜欢用借阅系统练习数据库。')
  await click('button','发送消息')
  await visible('.conversation','COUNT(*) 可以统计行数')
  await click('button','退出登录')
  await fill('#email',email)
  await fill('#password',password)
  await click('button[type="submit"]','登录')
  await visible('#conversation-title','Mentor 主对话')
  await fill('.composer textarea','上次旁聊中我说喜欢用什么练习数据库？')
  await click('button','发送消息')
  await visible('.conversation','可以接着用借阅系统练习。')
  await driver.until('open sources of the recalled reply',()=>driver.evaluate(`(() => {
    const reply=[...document.querySelectorAll('.mentor-bubble')].find(node=>node.textContent.includes('可以接着用借阅系统练习'))
    const summary=reply?.querySelector('.mentor-sources summary')
    if (!summary) return false
    if (!summary.parentElement.open) summary.click()
    return true
  })()`))
  await click('.mentor-sources[open] a','旁聊「复习偏好」中的原始留言')
  await visible('h1','原始留言')
  await visible('.original-text','我喜欢用借阅系统练习数据库。')
}
