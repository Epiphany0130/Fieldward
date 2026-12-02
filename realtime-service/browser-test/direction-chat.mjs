import assert from 'node:assert/strict'
import {actions} from './student-browser-actions.mjs'

export async function exerciseDirectionChat(driver) {
  const {click,fill,visible} = actions(driver)
  await click('main a', '返回工作台')
  async function say(message) {
    await fill('.composer textarea', message)
    await click('.composer button', '发送消息')
  }
  await say('你建议我换到大数据开发吗？')
  await visible('.mentor-bubble:last-of-type', 'COUNT(*) 可以统计行数')
  assert.equal(await driver.evaluate("document.querySelectorAll('.direction-change-action').length"),0)
  await say('我想换个方向。')
  await visible('.mentor-bubble','你想换到哪个职业方向')
  await say('我想从 Java 后端开发转到大数据开发。')
  await visible('.mentor-bubble','新增能力')
  await click('.direction-change-action button','取消')
  await visible('.direction-change-action','已取消')
  await say('我决定换到大数据开发。')
  await visible('.direction-change-action button','确认切换')
  await driver.call('Page.reload',{ignoreCache:true})
  await visible('.direction-change-action button','确认切换')
  await click('.direction-change-action button','确认切换')
  await visible('.direction-change-action','已确认切换')
  await visible('.fit-banner h2','大数据开发')
}
