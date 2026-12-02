<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { api, errorMessage } from '../api'
import type { CareerState } from '../career'
import DesktopCall from '../components/DesktopCall.vue'
import { account } from '../session'
import { observeSessionChanges } from '../sessionSignal.mjs'

type Mode = 'PHONE' | 'VIDEO'
interface Progress {
  accountId: string; sessionId: string; directionId: string; mode: Mode
  status: 'ACTIVE' | 'PAUSED' | 'COMPLETED'; question: string; revision: number; readyToFinish: boolean
}
interface Availability {
  accountId: string; providerConfigured: boolean
  credits: { available: number; nextCost: number; low: boolean }
  progress: Progress | null
}
interface PendingAnswer { points: string; requestId: string; revision: number }

const base = '/mentor/desktop-diagnoses'
const owner = account.value?.id
const career = ref<CareerState>()
const availability = ref<Availability>()
const progress = ref<Progress | null>(null)
const mode = ref<Mode>('PHONE')
const consent = ref(false)
const connected = ref(false)
const busy = ref(false)
const notice = ref('')
const presentation = ref('')
const pending = ref<PendingAnswer>()
const unfinished = computed(() => progress.value && progress.value.status !== 'COMPLETED')
const completed = computed(() => progress.value?.status === 'COMPLETED')
let startRequest = crypto.randomUUID()
let active = true
let stopObserving = () => {}
function current() { return active && owner && account.value?.id === owner }
function update(value: Progress) {
  if (!current() || value.accountId !== owner || value.directionId !== career.value?.current?.directionId) return false
  progress.value = value
  mode.value = value.mode
  return true
}
function invalidate() {
  active = false
  connected.value = false
  pending.value = undefined
  progress.value = null
  window.location.reload()
}
async function validateOwner() {
  try { if ((await api<{id:string}>('/auth/me')).id !== owner && current()) invalidate() }
  catch { if (current()) { connected.value = false; consent.value = false; notice.value = '请重新确认登录状态后继续。' } }
}

async function load() {
  if (!current()) return
  busy.value = true
  notice.value = ''
  try {
    const state = await api<CareerState>('/career')
    if (!current()) return
    if (state.accountId !== owner) { invalidate(); return }
    career.value = state
    if (!state.current) return
    const query = new URLSearchParams({accountId: owner!,directionId:state.current.directionId})
    const status = await api<Availability>(base+'/current?'+query)
    if (!current()) return
    if (status.accountId !== owner) { invalidate(); return }
    availability.value = status
    if (status.progress) update(status.progress)
  } catch (e) { if (current()) notice.value = errorMessage(e) }
  finally { if (current()) busy.value = false }
}

async function begin() {
  if (!current() || !career.value?.current || !consent.value || busy.value) return
  busy.value = true
  notice.value = ''
  try {
    const session = await api<Progress>(base,'POST',{ accountId:owner,directionId:career.value.current.directionId,
      requestId:startRequest,mode:mode.value,consent:consent.value })
    if (!update(session) || session.status === 'COMPLETED') return
    const question = await api<Progress>(base+'/'+session.sessionId+'/question','POST',{accountId:owner,requestId:crypto.randomUUID()})
    if (update(question)) connected.value = true
  } catch (e) { if (current()) notice.value = errorMessage(e) }
  finally { if (current()) busy.value = false }
}
async function finish() {
  if (!current() || !progress.value || busy.value || !progress.value.revision) return
  const session = progress.value
  busy.value = true
  notice.value = ''
  try {
    await api(base+'/'+session.sessionId+'/complete','POST',{accountId:owner,
      presentation: mode.value==='VIDEO' ? presentation.value : undefined})
    if (!current()) return
    connected.value = false
    progress.value = {...session,status:'COMPLETED'}
    consent.value = false
    pending.value = undefined
    startRequest = crypto.randomUUID()
    await load()
  } catch (e) { if (current()) notice.value = errorMessage(e) }
  finally { if (current()) busy.value = false }
}
async function send(points: string, explicitRetry = false) {
  if (!current() || !progress.value || !connected.value || busy.value || !points.trim()) return
  const session = progress.value
  const attempt = !explicitRetry && pending.value?.points === points ? pending.value : {points,requestId:crypto.randomUUID(),revision:session.revision}
  pending.value = attempt
  busy.value = true
  notice.value = ''
  try {
    const next = await api<Progress>(base+'/'+session.sessionId+'/answers','POST',{accountId:owner,...attempt})
    if (!update(next)) return
    pending.value = undefined
    if (next.status === 'COMPLETED') connected.value = false
  } catch (e) { if (current()) notice.value = errorMessage(e) }
  finally { if (current()) busy.value = false }
  if (current() && progress.value?.readyToFinish && connected.value) await finish()
}
function pause() {
  connected.value = false
  consent.value = false
  notice.value = '已断开设备。再次进入可从已保存的问题继续。'
}
onMounted(() => {
  stopObserving = observeSessionChanges(invalidate)
  window.addEventListener('focus',validateOwner)
  void load()
})
onBeforeUnmount(() => {
  active = false
  stopObserving()
  window.removeEventListener('focus',validateOwner)
})
</script>

<template>
  <main id="main" class="page student-diagnosis" tabindex="-1">
    <RouterLink :to="{name:'workspace'}">返回工作台</RouterLink>
    <h1>方向诊断</h1>
    <p v-if="!career && busy" role="status">正在读取简历和求职方向…</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <button v-if="!busy && !availability && notice" class="button" @click="load">重新加载</button>
    <section v-if="career && !career.resumeVersion" class="surface panel">
      <h2>先提交一份简历</h2>
      <p>诊断会从你的项目、学习经历或想尝试的工作入手。</p>
      <RouterLink :to="{name:'resume-upload'}">上传简历</RouterLink>
      <RouterLink :to="{name:'resume-draft'}">填写简历</RouterLink>
    </section>
    <section v-else-if="career && !career.current" class="surface panel">
      <h2>选择你想准备的方向</h2>
      <RouterLink :to="{name:'career-direction'}">选择求职方向</RouterLink>
    </section>
    <section v-else-if="career?.current" class="surface panel">
      <h2>{{ career.current.directionTitle }}</h2>
      <p v-if="!unfinished">简历第 {{ career.resumeVersion }} 版<span v-if="career.resumeName"> · {{ career.resumeName }}</span></p>
      <p v-if="completed"><RouterLink :to="{name:'direction-diagnosis-report',params:{directionId:career.current.directionId}}">查看诊断报告与个人学习路线</RouterLink></p>
      <template v-if="!connected">
        <p v-if="unfinished">已保存 {{ progress!.revision }} 轮回答，再次进入会继续上次的问题。</p>
        <p v-if="career.waitingForText && !unfinished">正在等待简历文字识别。<RouterLink :to="{name:'resume-upload'}">上传可读取的版本</RouterLink></p>
        <fieldset :disabled="busy || !!unfinished">
          <legend>诊断方式</legend>
          <label><input v-model="mode" type="radio" value="PHONE"> 电话诊断</label>
          <label><input v-model="mode" type="radio" value="VIDEO"> 视频诊断</label>
        </fieldset>
        <p v-if="availability">本阶段可用 {{ availability.credits.available }} 积分。开始预留 {{ availability.credits.nextCost }} 积分，生成报告后结算。</p>
        <p v-if="availability && !availability.providerConfigured" role="status">尚未配置 MiMo，暂时无法开始诊断。</p>
        <p v-if="!unfinished && availability?.credits.low">本阶段可用积分不足。</p>
        <label class="consent"><input v-model="consent" type="checkbox">
          <span>我同意将本次简历中的经历、求职方向和我确认的回答要点交给 MiMo 生成问题和能力初评。语音在本机处理。<template v-if="mode==='VIDEO'">画面仅在本机分析，报告可记录简短的画面建议。</template></span>
        </label>
        <button class="button button-primary" :disabled="busy || !consent || !availability?.providerConfigured || (!unfinished && (career.waitingForText || availability?.credits.low))" @click="begin">
          {{ busy ? '正在准备…' : (unfinished ? '继续' : '开始') + (mode==='VIDEO' ? '视频诊断' : '电话诊断') }}
        </button>
      </template>
      <template v-else-if="progress">
        <p>已保存 {{ progress.revision }} 轮回答</p>
        <h3 v-if="progress.question" aria-label="当前问题">{{ progress.question }}</h3>
        <DesktopCall v-if="!progress.readyToFinish" :mode="mode" :question="progress.question" :busy="busy"
                     @answer="send" @presentation="value => presentation = value || ''" @error="value => notice = value" />
        <template v-if="pending && !busy">
          <p>重新分析会再次请求 MiMo，本次诊断只结算一次积分。</p>
          <button class="button" @click="send(pending.points,true)">重新请求本轮分析</button>
        </template>
        <p v-if="progress.readyToFinish">本轮诊断已收集完毕，可生成报告。</p>
        <div class="actions">
          <button v-if="progress.revision" class="button button-primary" :disabled="busy" @click="finish">按已保存的回答生成报告</button>
          <button class="button button-quiet" :disabled="busy" @click="pause">暂停诊断</button>
        </div>
      </template>
    </section>
    <RouterLink :to="{name:'credits'}">查看积分记录</RouterLink>
  </main>
</template>
<style scoped>
.student-diagnosis { width: min(100% - 2rem, 48rem); display: grid; gap: 1rem; }
.student-diagnosis h1, .student-diagnosis h2, .panel p { margin: 0; }
.panel { display: grid; justify-items: start; gap: 1rem; padding: clamp(1rem, 3vw, 1.7rem); line-height: 1.65; }
.panel fieldset { display: flex; gap: 1.3rem; border: 0; padding: 0; margin: 0; }
.panel legend { font-weight: 650; }
.panel input { accent-color: var(--primary); }
.consent { display: flex; gap: .6rem; align-items: baseline; }
.actions { display: flex; gap: .75rem; flex-wrap: wrap; }
</style>
