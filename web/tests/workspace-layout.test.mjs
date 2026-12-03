import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compile } from '@vue/compiler-dom'
import { parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'

const source = readFileSync(new URL('../src/views/WorkspaceView.vue', import.meta.url), 'utf8')
const template = parse(source).descriptor.template.content
const { code } = compile(template, { mode: 'function', prefixIdentifiers: true })
const render = new Function('Vue', code)(Vue)
const link = { props: ['to'], setup: (_, { slots }) => () => Vue.h('a', slots.default()) }
async function page(overrides = {}) {
  const state = {
    loading:false, message:'', workspace:{ createdAt:'2026-09-01', latestResumeVersion:4, resumeName:'测试简历' },
    career:{ directionTitle:'后端实习', directionId:'backend', resumeVersion:3, id:'r1' },
    report:{ matchPercent:null }, nextStep:'继续核对索引证据', dateFormat:new Intl.DateTimeFormat('zh-CN'),
    account:{id:'s1'}, selectedSide:null, sides:[], sideTitle:'', sideError:'', creatingSide:false,
    historyEpoch:0, forgetNotice:'', learningPort:undefined, interviewReady:false, chatExpired(){},
    loadWorkspace(){}, refreshAfterForget(){}, createSide(){}, ...overrides,
  }
  const app=Vue.createSSRApp({
    render, setup:()=>state,
    components:{RouterLink:link, MentorChat:{render:()=>Vue.h('div',{'data-conversation':'ready'})},LocalLearningCall:{render:()=>null}},
  })
  return renderToString(app)
}

test('workspace opens with the actual next step and places the active chat before its material rail', async () => {
  const html=await page()
  assert.match(html,/<header[^>]*>(?:(?!<\/header>)[\s\S])*学生工作台(?:(?!<\/header>)[\s\S])*继续核对索引证据[\s\S]*?<\/header>/)
  assert.ok(html.indexOf('data-conversation') < html.indexOf('后端实习'))
  const rail=html.match(/<aside\b[^>]*>([\s\S]*?)<\/aside>/)?.[1]
  assert.ok(rail)
  for (const label of ['后端实习','简历初评暂未评分','我的简历','测试简历','新建旁聊或通用学习主题']) assert.ok(rail.includes(label),label)
  assert.doesNotMatch(await page({nextStep:''}),/继续核对索引证据|workspace-guidance/)
})
test('unassessed directions retain their actual status and workspace recovery keeps its shortcuts', async () => {
  const state=await page({report:null,career:{id:'r2',directionId:'design',directionTitle:'产品设计',status:'FAILED'}})
  assert.match(state,/<aside[^>]*>[\s\S]*产品设计[\s\S]*分析未完成，可以重试。/)
  for (const label of ['查看方向与分析状态','方向课程与诊断结果','上传新版本','创建旁聊','浏览岗位']) assert.ok(state.includes(label),label)
  const error=await page({message:'工作台暂时不可用'})
  assert.match(error,/role="alert"[^>]*>工作台暂时不可用/)
  for (const label of ['重新加载','开始方向诊断','我的积分','我的面经','准备模拟面试']) assert.ok(error.includes(label),label)
  assert.doesNotMatch(error,/data-conversation|继续核对索引证据/)
})
