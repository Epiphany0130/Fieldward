export async function exercisePausedDiagnosis({evaluate, until, clickButton, waitForFrame, frames, email, password, otherEmail, camera}) {
  const kind = camera ? '视频' : '电话'
  const text = phrase => until(phrase, () => evaluate(`document.querySelector('main')?.innerText.includes(${JSON.stringify(phrase)})`))
  const connect = async (label, count) => {
    await clickButton(label)
    try { await waitForFrame('Received', 'opened', count) }
    catch (error) {
      const state = await evaluate("({status:document.querySelector('main [role=status]')?.textContent,requests:performance.getEntriesByType('resource').filter(e=>e.name.includes('/api/realtime/')).slice(-8).map(e=>[new URL(e.name).pathname.replace(/[a-f\\d-]{32,}/g,'id'),e.responseStatus])})")
      throw Error(`connection ${count}: ${JSON.stringify(state)}`,{cause:error})
    }
  }
  const answer = async (count) => {
    const chunks = (frames.get('Network.webSocketFrameSent/pcm_chunk') || 0) + 1
    await clickButton('开始说话')
    await waitForFrame('Sent','pcm_chunk',chunks)
    await clickButton('结束说话')
    await waitForFrame('Received','turn_complete',count)
  }
  await evaluate(`window.WebSocket = class extends WebSocket {
    constructor(...args) {super(...args); if (String(args[0]).startsWith('ws://127.0.0.1:')) window.mediaSocket=this}
  }`)
  await connect('开始'+kind+'诊断', 1)
  await answer(1)
  await text('请说明你在项目中负责的部分。')
  await clickButton('开始说话')
  await waitForFrame('Sent','pcm_start',2)
  await evaluate('window.mediaSocket.close()')
  await text('已保存 1 轮')
  await until('microphone released on lost connection', () => evaluate("capturedTracks.every(track=>track.readyState==='ended')"))
  async function switchStudent(loginEmail) {
    await clickButton('退出登录')
    await until('signed out', () => evaluate("location.pathname === '/login' && !!document.querySelector('#password')"))
    for (const [selector,value] of [['#email',loginEmail],['#password',password]]) {
      await evaluate(`{let field=document.querySelector(${JSON.stringify(selector)});field.value=${JSON.stringify(value)};field.dispatchEvent(new Event('input',{bubbles:true}))}`)
    }
    await evaluate("document.querySelector('button[type=submit]').click()")
    await until('signed back in', () => evaluate("!!document.querySelector('main a[href=\"/workspace/diagnosis\"]')"))
    await evaluate("document.querySelector('main a[href=\"/workspace/diagnosis\"]').click()")
  }
  await switchStudent(otherEmail)
  await until('the second account can start its own fresh phone diagnosis', () => evaluate(
    "Array.from(document.querySelectorAll('main button')).some(b=>!b.disabled && b.textContent.trim()==='开始电话诊断') && !document.querySelector('main').innerText.includes('已保存')"))
  await switchStudent(email)
  await text('已保存 1 轮')
  await text('请说明你在项目中负责的部分。')
  if (camera) {
    await until('stored video mode selected after login', () => evaluate("!!document.querySelector('input[value=VIDEO]:checked')"))
    const before = await evaluate('capturedTracks.length')
    await camera('denied')
    await clickButton('继续视频诊断')
    await text('设备权限')
    await until('denied resume keeps checkpoint and releases devices', () => evaluate(`capturedTracks.length===${before} && capturedTracks.every(t=>t.readyState==='ended') && [...document.querySelectorAll('main button')].some(b=>!b.disabled && b.textContent.trim()==='继续视频诊断')`))
    await camera('granted')
  }
  await connect('继续'+kind+'诊断',2)
  await text('请说明你在项目中负责的部分。')
  await clickButton('暂停诊断')
  await text('已保存 1 轮')
  await connect('继续'+kind+'诊断',3)
  if (camera) await until('all three connections reacquired video once', () => evaluate("sampledCameraFrames===3 && capturedTracks.filter(t=>t.kind==='video').length===3 && capturedTracks.filter(t=>t.kind==='audio').length===3"))
  const previous = Number(await evaluate("window.capturedTracks.length"))
  await answer(2)
  await clickButton('完成诊断')
  await waitForFrame('Received','completed')
  await text('查看诊断报告与个人学习路线')
  await until('all resumed devices released',()=>evaluate(`capturedTracks.length===${previous} && capturedTracks.every(t=>t.readyState==='ended')`))
}
