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
}
