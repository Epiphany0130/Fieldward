import assert from 'node:assert/strict'
import { test } from 'node:test'
import { watchCallCredits } from '../src/callCredits.mjs'

test('connected phone call refreshes its own stage, clears a recovered warning and stops on disconnect', async t => {
  t.mock.timers.enable({apis:['setTimeout']})
  const urlLog=[], updates=[]
  let available=2
  const read=async (url, options) => {
    urlLog.push(url)
    assert.equal(options.cache,'no-store')
    return Response.json({balance:10,available,nextCost:3,low:available<3})
  }
  const stop=watchCallCredits('42','INTERVIEW',value=>updates.push(value), read)
  await new Promise(resolve=>setImmediate(resolve))
  assert.equal(updates.at(-1).low,true)
  assert.equal(updates.at(-1).balance,10)
  available=3
  t.mock.timers.tick(15000)
  await new Promise(resolve=>setImmediate(resolve))
  assert.equal(updates.at(-1).low,false)
  assert.deepEqual(urlLog,['/api/realtime/call-credits?accountId=42&stage=INTERVIEW','/api/realtime/call-credits?accountId=42&stage=INTERVIEW'])
  stop()
  t.mock.timers.tick(30000)
  assert.equal(urlLog.length,2)
})

test('a failed read cannot invent a low balance, and a stale account response cannot update the page', async t => {
  t.mock.timers.enable({apis:['setTimeout']})
  const updates=[]
  let respond,signal
  const stop=watchCallCredits('73','DIAGNOSIS',value=>updates.push(value),async (url,options)=>{
    assert.equal(url,'/api/realtime/call-credits?accountId=73&stage=DIAGNOSIS')
    if (!signal) {signal=options.signal;return new Response(null,{status:503})}
    signal=options.signal
    return new Promise(resolve=>{respond=resolve})
  })
  await new Promise(resolve=>setImmediate(resolve))
  assert.deepEqual(updates,[null])
  t.mock.timers.tick(15000)
  stop()
  assert.equal(signal.aborted,true)
  respond(Response.json({balance:0,available:0,nextCost:3,low:true}))
  await new Promise(resolve=>setImmediate(resolve))
  assert.deepEqual(updates,[null])
})

test('actual call status template displays the balance and warns only for the affected stage', async () => {
  const { readFileSync } = await import('node:fs')
  const { parse } = await import('@vue/compiler-sfc')
  const { compile } = await import('@vue/compiler-dom')
  const Vue = await import('vue')
  const { renderToString } = await import('vue/server-renderer')
  const file = new URL('../src/components/CallCreditStatus.vue', import.meta.url)
  const { descriptor } = parse(readFileSync(file,'utf8'))
  const render = new Function('Vue',compile(descriptor.template.content,{prefixIdentifiers:true}).code)(Vue)
  const display = (credit,stage) => renderToString(Vue.createSSRApp({setup:()=>({credit,stage}),render}))
  for (const [stage, label] of [['DIAGNOSIS','诊断'], ['INTERVIEW','面试']]) {
    const critical = await display({balance:5,available:0,nextCost:3,low:true},stage)
    assert.match(critical,/账户余额 5 积分/)
    assert.match(critical,/role="alert"/)
    assert.ok(critical.includes('再次开始'+label+'需要 3 积分'))
    const sufficient = await display({balance:8,available:3,nextCost:3,low:false},stage)
    assert.match(sufficient,/账户余额 8 积分/)
    assert.doesNotMatch(sufficient,/role="alert"/)
  }
  assert.doesNotMatch(await display(null,'INTERVIEW'),/role="alert"/)
})
