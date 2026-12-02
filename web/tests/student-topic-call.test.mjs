import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'

const source=await readFile(new URL('../src/components/MentorChat.vue',import.meta.url),'utf8')
const render=Vue.compile(parse(source).descriptor.template.content)
async function controls(topicTitle) {
  const app=Vue.createSSRApp({
    components:Object.fromEntries(['MentorForgetPicker','MentorMarkdown','MentorDirectionChange','DesktopCall']
      .map(name=>[name,{template:'<div></div>'}])),
    data:()=>({topicTitle,mode:'TEXT',turns:[],sideId:'31',nextBefore:null,pending:null,active:null,
      ready:true,available:true,syncing:false,busy:false,canSend:false,draft:'',readOnly:false,message:'',
      loading:false,choosingScope:false,forgetProposal:null,capabilityNotice:'',aborter:null}),
    methods:{submit(){},onEnter(){}},render,
  })
  app.config.warnHandler=()=>{}
  return await renderToString(app)
}
test('knowledge-point chat starts in text and allows selecting phone or video',async()=>{
  const html=await controls('SQL')
  assert.match(html,/给 Mentor 发消息/)
  assert.match(html,/电话讲练/)
  assert.match(html,/视频讲练/)
})
test('ordinary side chat stays text-only',async()=>{
  const html=await controls(undefined)
  assert.doesNotMatch(html,/电话讲练|视频讲练/)
})
