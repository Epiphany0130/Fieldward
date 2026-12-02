import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'

const source=await readFile(new URL('../src/views/InterviewSetupView.vue',import.meta.url),'utf8')
const render=Vue.compile(parse(source).descriptor.template.content)
async function entry(port) {
  const app=Vue.createSSRApp({
    components:{
      RouterLink:{template:'<a><slot/></a>'},
      LocalInterviewControls:{template:'<div>fixture controls</div>'},
      StudentInterviewCall:{template:'<div>ordinary controls</div>'},
    },
    data:()=>({selection:{kind:'direction',directionId:'java-backend',resumeVersion:1},
      loading:false,error:'',busy:false,resumes:[{version:1}],jobs:[],directions:[],mode:'PHONE',account:{id:'1'},interviewPort:port}),
    methods:{load(){}},render,
  })
  return renderToString(app)
}
test('ordinary interview route renders the student call without local experiment configuration',async () => {
  assert.match(await entry(undefined),/ordinary controls/)
})
test('opted-in local interview keeps the separate fixture transport',async () => {
  assert.match(await entry(9000),/fixture controls/)
  assert.doesNotMatch(await entry(9000),/ordinary controls/)
})
