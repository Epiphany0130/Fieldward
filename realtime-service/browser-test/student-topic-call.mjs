import assert from 'node:assert/strict'
import {withSignedInChrome} from './signed-in-chrome.mjs'
import {actions} from './student-browser-actions.mjs'
import {setTimeout as sleep} from 'node:timers/promises'

await withSignedInChrome(async ({browser,base,until}) => {
  const evaluate=expression=>browser.evaluate(expression)
  const {click,visible,fill}=actions({evaluate,until})
  await browser.navigate(base+'/workspace?side='+encodeURIComponent(process.env.FIELDWARD_TEST_SIDE))
  await visible('main h2','SQL')
  await visible('.composer','给 Mentor 发消息')
  await evaluate(`{
    window.tracks=[]; window.heard=[];
    const capture=navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.getUserMedia=async options=>{
      const stream=await capture(options); window.tracks.push(...stream.getTracks()); return stream;
    };
    window.SpeechSynthesisUtterance=class {constructor(text){this.text=text}};
    Object.defineProperty(window,'speechSynthesis',{value:{getVoices:()=>[{lang:'zh-CN',localService:true}],
      cancel(){},speak(utterance){window.heard.push(utterance.text)}}});
    true;
  }`)
  for (const [mode,points,reply] of [['电话','按部门分组','分组表达清楚。接下来如何处理空值？'],['视频','过滤空值','请比较过滤前后的计数。']]) {
    await click('main button',mode+'讲练')
    await click('main button','开始说话')
    await visible('[aria-label="语音回答"]','正在收音')
    assert.equal(await evaluate("window.tracks.some(t=>t.kind==='audio' && t.readyState==='live')"),true)
    assert.equal(await evaluate("window.tracks.some(t=>t.kind==='video' && t.readyState==='live')"),mode==='视频')
    await sleep(720)
    await click('main button','结束说话')
    await until('local speech points awaiting confirmation',()=>evaluate('document.querySelector(".desktop-call textarea")?.value === "语音草稿待核对"'))
    assert.equal(await evaluate("!![...document.querySelectorAll('.user-bubble')].find(x=>x.textContent.includes('语音草稿'))"),false)
    await fill('.desktop-call textarea',points)
    await click('main button','确认并提交要点')
    await visible('.mentor-bubble',reply)
    await until('tutor reply passed to local voice',()=>evaluate('window.heard.includes('+JSON.stringify(reply)+')'))
    await until('capture tracks ended',()=>evaluate("window.tracks.every(t=>t.readyState==='ended')"))
  }
  await click('main button','结束通话')
  await visible('.composer','给 Mentor 发消息')
  assert.deepEqual(await evaluate("[...document.querySelectorAll('.user-bubble p')].map(e=>e.innerText)"),['按部门分组','过滤空值'])
},{fakeDevices:true})
