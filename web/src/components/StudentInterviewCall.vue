<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import DesktopCall from './DesktopCall.vue'
import { api, ApiError, errorMessage } from '../api'
import { account } from '../session'
import { observeSessionChanges } from '../sessionSignal.mjs'
import { canStartInterview, type InterviewSelection } from '../interviewSetup.mjs'

type Mode = 'PHONE' | 'VIDEO'
interface Open {
  id: string; mode: Mode; ordinal: number; question: string | null; pending: boolean; retryable: boolean; revision: number
  resumeVersion: number; jobVersion: number | null; directionId: string | null
}
interface Topic { question: string; answerHighlights: string; feedback: string }
interface Report { target: string; summary: string; topics: Topic[] }
const props=defineProps<{owner:string; mode:Mode; selection:InterviewSelection}>()
const emit=defineEmits<{busy:[value:boolean]; restore:[selection:InterviewSelection,mode:Mode]}>()
const path='/realtime/student-interviews'
const call=ref<Open | null>(null)
const report=ref<Report | null>(null)
const working=ref(false), checking=ref(true), uncertain=ref(false)
const error=ref(''), message=ref(''), presentation=ref('')
let mounted=true
let unsubscribe=() => {}
let startKey=crypto.randomUUID()
const current=() => mounted && account.value?.id===props.owner
const locked=computed(() => working.value || checking.value || Boolean(call.value))
watch(locked,value => emit('busy',value),{immediate:true})

function restore(session:Open) {
  call.value=session
  emit('restore',{
    kind:session.jobVersion==null ? 'direction':'job',resumeVersion:session.resumeVersion,
    jobVersion:session.jobVersion ?? undefined,directionId:session.directionId ?? '',unavailable:false,
  },session.mode)
}
async function load() {
  checking.value=true; error.value=''
  try {
    const session=await api<Open | null>(path+'/active?accountId='+encodeURIComponent(props.owner))
    if (!current()) return
    if (session) restore(session)
    else {
      if (call.value) {
        message.value='本次练习已结束。已保存的报告可在“我的面经”查看。'
        startKey=crypto.randomUUID()
      }
      call.value=null
    }
    uncertain.value=false
  } catch(e) {
    if (current()) { error.value=errorMessage(e); uncertain.value=true }
  } finally { if (current()) checking.value=false }
}
async function turn(points:string,retry=false) {
  const session=call.value
  if (!session || working.value || !current()) return
  working.value=true; error.value=''; message.value=''
  try {
    const reply=await api<{question:string | null;report:Report | null}>(path+'/'+session.id+(retry ? '/retry' : '/turn'),'POST',{
      accountId:props.owner, ordinal:session.ordinal,...(retry ? {revision:session.revision} : {points}),
      presentation:session.ordinal===2 && session.mode==='VIDEO' ? presentation.value : undefined,
    })
    if (!current()) return
    if (reply.report) {
      report.value=reply.report; call.value=null
      startKey=crypto.randomUUID(); message.value='两轮练习已完成，面经已保存。'
    } else {
      call.value={...session,question:reply.question,ordinal:session.ordinal+1,pending:false,retryable:false,revision:session.revision+(retry ? 1 : 0)}
    }
  } catch(e) {
    if (!current()) return
    uncertain.value=true
    if (e instanceof ApiError && e.status===502) await load()
    if (current()) error.value=errorMessage(e)
  } finally { if (current()) working.value=false }
}
async function start() {
  if (locked.value || !current() || !canStartInterview(props.selection,true)) return
  working.value=true; error.value=''; message.value=''; presentation.value=''; report.value=null
  try {
    const selection=props.selection
    const session=await api<Open>(path,'POST',{
      accountId:props.owner,requestId:startKey,consent:true,mode:props.mode,resumeVersion:selection.resumeVersion,
      jobVersion:selection.kind==='job' ? selection.jobVersion : null,directionId:selection.kind==='direction' ? selection.directionId : null,
    })
    if (!current()) return
    restore(session)
  } catch(e) {
    if (current()) {
      error.value=errorMessage(e)
      if (!(e instanceof ApiError) || e.status===409) uncertain.value=true
    }
  } finally { if (current()) working.value=false }
  if (current() && call.value?.ordinal===0 && !call.value.pending) await turn('')
}
async function stop() {
  if (!call.value || working.value || !current()) return
  working.value=true; error.value=''
  try {
    const result=await api<{reservation:string}>(path+'/'+call.value.id+'/cancel','POST',{accountId:props.owner})
    if (!current()) return
    message.value=result.reservation==='RELEASED' ? '本次预留已释放。'
      : result.reservation==='SETTLED' ? '本次练习已结束，已结算积分。' : '本次练习已暂停，积分预留待核实。'
    call.value=null; uncertain.value=false; startKey=crypto.randomUUID()
  } catch(e) {
    if (current()) { error.value=errorMessage(e); uncertain.value=true }
  } finally { if (current()) working.value=false }
}
function invalidate() {
  mounted=false; call.value=null; report.value=null; presentation.value=''
  window.location.reload()
}
async function verifyOwner() {
  try {
    const verified=await api<{id:string}>('/auth/me')
    if (current() && verified.id!==props.owner) invalidate()
  } catch(e) {
    if (current() && e instanceof ApiError && e.status===401) invalidate()
  }
}
onMounted(() => {
  unsubscribe=observeSessionChanges(invalidate)
  window.addEventListener('focus',verifyOwner)
  void load()
})
onBeforeUnmount(() => {
  mounted=false; unsubscribe()
  window.removeEventListener('focus',verifyOwner)
})
</script>
<template>
  <section class="student-interview" aria-label="模拟面试">
    <template v-if="!call && !report">
      <p>点击开始，即同意将所选简历、面试目标和你确认的回答要点交给 MiMo 出题和追问。完成后可逐题复盘。</p>
      <p>开始时预留面试积分。结束时，首题生成失败会释放预留，已有可查看的题目则结算一次。</p>
    </template>
    <p v-if="checking" role="status">正在读取面试状态…</p>
    <p v-if="working" role="status">{{ call?.ordinal===2 ? '正在整理面经…' : '正在准备面试问题…' }}</p>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <button v-if="uncertain || call?.pending" type="button" :disabled="working || checking" @click="load">重新读取面试状态</button>
    <button v-if="!call && !uncertain" type="button" class="button button-primary"
      :disabled="locked || !canStartInterview(selection,true)" @click="start">{{ report ? '再练一次' : '开始模拟面试' }}</button>
    <template v-if="call">
      <template v-if="!call.pending && !uncertain">
        <button v-if="!call.question && !working" type="button" @click="turn('')">获取第一道题</button>
        <template v-if="call.question">
          <h2>{{ call.ordinal===1 ? '第一题' : '追问' }}</h2>
          <p aria-label="当前面试问题">{{ call.question }}</p>
          <DesktopCall :question="call.question" :busy="working" :mode="call.mode" @answer="turn"
            @presentation="presentation=$event" @error="error=$event"/>
        </template>
      </template>
      <template v-if="call.retryable">
        <p>再次生成会向 MiMo 发送这一轮已确认的材料，继续使用原积分预留。暂停超过 24 小时将自动结束，并按已生成的题目结算或释放预留。</p>
        <button type="button" :disabled="working || checking" @click="turn('',true)">重新生成本轮</button>
      </template>
      <p v-else-if="call.pending" role="status">上一轮请求正在处理或等待核实，可重新读取状态。</p>
      <button type="button" :disabled="working || checking" @click="stop">结束本次练习</button>
    </template>
    <p v-if="presentation">视频练习建议：{{ presentation }}</p>
    <article v-if="report">
      <h2>{{ report.target }} · 面试复盘</h2>
      <p>{{ report.summary }}</p>
      <section v-for="(topic,index) in report.topics" :key="index">
        <h3>{{ topic.question }}</h3>
        <p>你的回答要点：{{ topic.answerHighlights }}</p>
        <p>反馈：{{ topic.feedback }}</p>
      </section>
    </article>
    <p><RouterLink :to="{name:'interview-reports'}">我的面经</RouterLink> · <RouterLink :to="{name:'credits'}">积分记录</RouterLink></p>
  </section>
</template>
<style scoped>
.student-interview { border-top: 1px solid var(--border); padding-block: 1rem; }
button { min-height:44px; margin: .25rem .5rem .25rem 0; }
</style>
