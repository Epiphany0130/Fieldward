<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import CallCreditStatus from './CallCreditStatus.vue'
import { account } from '../session'
import { api, errorMessage } from '../api'
import { browserPhone } from '../browserPhone.mjs'
import { observeSessionChanges } from '../sessionSignal.mjs'
import { canStartInterview, type InterviewSelection } from '../interviewSetup.mjs'

const props = defineProps<{ port: number; selection: InterviewSelection; mode: string }>()
const emit = defineEmits<{ busy: [value: boolean] }>()
const router = useRouter()
const fixtures = import.meta.env.DEV && import.meta.env.VITE_FIELDWARD_INTERVIEW_FIXTURES === '1'
const phase = ref<'idle'|'starting'|'ready'|'recording'|'waiting'|'answered'|'finishing'>('idle')
const question = ref(''), status = ref('')
let generation = 0
let session: { id: string; owner: string } | undefined
let invalidated = false

const pcm = browserPhone({
  fixtureOnly: fixtures, allowFixtureVideo: fixtures, readyTimeoutMs: fixtures ? 32000 : 15000,
  onPlaybackError: () => { status.value='浏览器阻止播放合成提示音，仍可阅读题目。' },
  onQuestion: text => { question.value=text },
  onTurnComplete: text => {
    question.value=text
    phase.value=text ? 'ready' : 'answered'
    status.value=text ? '请回答追问。' : '两轮练习已结束，可以生成面经。'
  },
  onStatus: text => {
    if (!pcm.socket && phase.value!=='idle' && phase.value!=='finishing' && phase.value!=='starting') {
      stop()
      status.value='连接中断，请查看积分记录后重试。'
    } else if (phase.value==='finishing') status.value=text
  },
  onCompleted: () => {
    if (phase.value!=='finishing' || session?.owner!==account.value?.id) return
    session=undefined
    phase.value='idle'
    emit('busy',false)
    void router.push({name:'interview-reports'})
  },
  reportLabels: {
    uncertain:'面经保存状态待确认，请查看我的面经或积分记录。',
    completed:'面经已保存。', generating:'正在保存面经…',
  },
})

async function release(active: { id: string; owner: string }) {
  if (account.value?.id!==active.owner) return
  try { await api('/realtime/local-interviews/'+active.id+'/cancel','POST',{accountId:active.owner}) }
  catch { /* The server releases abandoned local reservations after the grant expires. */ }
}
function stop() {
  generation++
  const active=session, finishing=phase.value==='finishing'
  session=undefined
  pcm.stop()
  phase.value='idle'
  question.value=''
  status.value=finishing ? '请在我的面经中确认保存结果。' : '已断开。'
  emit('busy',false)
  if (active && !finishing) void release(active)
}
async function begin() {
  const owner=account.value?.id
  if (invalidated || !owner || !Number.isSafeInteger(Number(owner)) || phase.value!=='idle' ||
      !canStartInterview(props.selection,['PHONE','VIDEO'].includes(props.mode))) return
  const epoch=++generation
  phase.value='starting'
  status.value=fixtures ? '正在为虚构项目生成面试首问…' : '正在连接麦克风和本地服务…'
  emit('busy',true)
  try {
    const started=await api<{id:string;grant:string}>('/realtime/local-interviews','POST',{
      accountId:owner, requestId:crypto.randomUUID(), mode:props.mode, resumeVersion:props.selection.resumeVersion,
      ...(props.selection.kind==='job' ? {jobVersion:props.selection.jobVersion} : {directionId:props.selection.directionId}),
    })
    if (generation!==epoch || account.value?.id!==owner) { void release({id:started.id,owner}); return }
    session={id:started.id,owner}
    await pcm.connectReady({port:props.port,account:Number(owner),session:started.id,grant:started.grant,mode:props.mode})
    if (generation!==epoch) return
    phase.value='ready'
    status.value=fixtures ? '请选择合成回答。' : '已连接。每段回答最长 10 秒。'
  } catch (e) {
    if (generation!==epoch) return
    stop()
    status.value=errorMessage(e)+(fixtures ? ' 请核对合成简历、面试目标和本地服务。' : ' 请检查所选设备权限和本地服务。')+' 测试积分可在积分记录中核对。'
  }
}
function answerFixture(answer: string) {
  if (!fixtures || phase.value!=='ready') return
  phase.value='waiting'
  status.value='正在分析所选合成回答…'
  pcm.submitFixture(answer)
}
function speak() {
  if (phase.value!=='ready') return
  pcm.startTurn()
  phase.value='recording'
}
function endTurn() {
  if (phase.value!=='recording') return
  pcm.endTurn()
  phase.value='waiting'
}
function finish() {
  if (phase.value!=='answered') return
  phase.value='finishing'
  pcm.completeDiagnosis()
}
function invalidate() {
  invalidated=true
  stop()
  window.location.reload()
}
async function checkOwner() {
  if (!session) return
  const epoch=generation, owner=session.owner
  try {
    const verified=await api<{id:string}>('/auth/me')
    if (generation===epoch && verified.id!==owner) invalidate()
  } catch { if (generation===epoch) stop() }
}
const unsubscribe=observeSessionChanges(invalidate)
watch(() => account.value?.id,stop,{flush:'sync'})
onMounted(() => { window.addEventListener('pagehide',stop); window.addEventListener('focus',checkOwner) })
onBeforeUnmount(() => {
  unsubscribe()
  window.removeEventListener('pagehide',stop)
  window.removeEventListener('focus',checkOwner)
  stop()
})
</script>

<template>
  <p v-if="fixtures">MiMo 合成面试使用虚构项目「Spring Boot 订单查询与创建接口」与预制语音。可选择 Java 后端开发方向或「后端实习合成岗位」。完成后将结算预留的测试积分。</p>
  <p v-else>本地面试练习使用麦克风和合成提示音，根据回答时长选择追问。请使用测试账号，完成后会结算预留的测试积分。</p>
  <p v-if="mode==='VIDEO'">浏览器在本机采样一帧后关闭摄像头，只发送亮度和肩部构图分类。请单人正对镜头，头部和双肩入镜。无法可靠识别时，面经会显示“肩部构图未评估”。这些建议不计入能力或岗位匹配。</p>
  <p v-if="question" aria-label="当前面试问题">{{ question }}</p>
  <p role="status">{{ status }}</p>
  <CallCreditStatus v-if="account && phase!=='idle' && phase!=='starting' && phase!=='finishing'" :owner="account.id" stage="INTERVIEW" />
  <button v-if="phase==='idle'" type="button" :disabled="!canStartInterview(selection,['PHONE','VIDEO'].includes(mode))" @click="begin">开始模拟面试</button>
  <template v-if="phase==='ready' && fixtures">
    <button type="button" @click="answerFixture('sql-index')">使用慢查询排查的合成回答</button>
    <button type="button" @click="answerFixture('request-validation')">使用请求校验的合成回答</button>
  </template>
  <button v-else-if="phase==='ready'" type="button" @click="speak">开始说话</button>
  <button v-if="phase==='recording'" type="button" @click="endTurn">结束说话</button>
  <button v-if="phase==='answered'" type="button" @click="finish">完成面试</button>
  <button v-if="phase!=='idle'" type="button" @click="stop">断开</button>
  <p><RouterLink :to="{name:'interview-reports'}">我的面经</RouterLink> · <RouterLink :to="{name:'credits'}">积分记录</RouterLink></p>
</template>
