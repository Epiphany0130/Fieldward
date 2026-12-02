<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api, errorMessage } from '../api'
import type { CareerState } from '../career'
import CallCreditStatus from '../components/CallCreditStatus.vue'
import { account } from '../session'
import { diagnosisPort } from '../diagnosisConfig'
import { browserDiagnosis } from '../localDiagnosis.mjs'

const fixtureOnly = Boolean(diagnosisPort && import.meta.env.DEV && import.meta.env.VITE_FIELDWARD_DIAGNOSIS_FIXTURES === '1')
const submittedFixtures = ref<string[]>([])
const waiting = ref(false)
const direction = ref<CareerState['current']>(null)
type Mode = 'PHONE' | 'VIDEO'
const mode = ref<Mode>('PHONE')
const status = ref('')
interface Progress { sessionId: string; mode: Mode; status: string; revision: number; summary: string; question: string }
const saved = ref<Progress | null>(null)
const question = ref('')
const loadedProgress = ref(false)
let progressGeneration = 0
const completedDirection = ref('')
const connected = ref(false)
const connecting = ref(false)
let active = true
let retry: ReturnType<typeof setTimeout> | undefined
async function loadProgress(selected: Mode | null = mode.value) {
  clearTimeout(retry)
  const owner = account.value?.id, target = direction.value?.directionId, epoch = ++progressGeneration
  if (!active || !owner || !target) return
  loadedProgress.value = false
  try {
    const result = await api<{accountId: string; progress: Progress | null}>(`/realtime/local-diagnosis/progress?directionId=${encodeURIComponent(target)}${selected ? '&mode=' + selected : ''}`)
    if (!active || epoch !== progressGeneration || account.value?.id !== owner || direction.value?.directionId !== target) return
    if (result.accountId !== owner) return
    saved.value = result.progress
    if (saved.value) mode.value = saved.value.mode
    loadedProgress.value = true
    if (saved.value?.status === 'ACTIVE' && !connected.value) retry = setTimeout(loadProgress, 1200)
  } catch (error) {
    if (active && epoch === progressGeneration && account.value?.id === owner) {
      loadedProgress.value = false
      status.value = errorMessage(error)
    }
  }
}
const flow = diagnosisPort && browserDiagnosis({
  port: diagnosisPort, fixtureOnly,
  onQuestion: text => { if (active && text) { question.value = text; waiting.value = false } },
  onCompleted: () => { if (active && direction.value) completedDirection.value = direction.value.directionId },
  onInvalidated: () => window.location.reload(),
  getAccount: () => account.value?.id,
  onState(text, ready) { if (active) {
    const wasConnected = connected.value
    status.value = text; connected.value = ready
    if (wasConnected && !ready) { loadedProgress.value = false; void loadProgress() }
  } },
})
async function loadDirection() {
  const owner = account.value?.id
  try {
    const state = await api<CareerState>('/career')
    if (active && owner === account.value?.id && state.accountId === owner) {
      direction.value = state.current
      await loadProgress(fixtureOnly ? 'PHONE' : null)
    }
  } catch (error) {
    if (active && owner === account.value?.id) status.value = errorMessage(error)
  }
}
async function begin() {
  if (!flow || !direction.value || connecting.value || connected.value || !loadedProgress.value || (saved.value && saved.value.status !== 'PAUSED')) return
  completedDirection.value = ''
  submittedFixtures.value = []; waiting.value = false
  connecting.value = true
  try { await flow.start(direction.value.directionId, mode.value, saved.value?.sessionId) }
  finally { connecting.value = false; if (!connected.value) void loadProgress() }
}
function submitFixture(answer: string) {
  if (!flow || waiting.value || submittedFixtures.value.includes(answer)) return
  waiting.value = true
  submittedFixtures.value.push(answer)
  flow.submitFixture(answer)
}
function stop() { flow && flow.stop() }
watch(() => account.value?.id, () => { stop(); progressGeneration++; clearTimeout(retry); loadedProgress.value = false; saved.value = null; question.value = ''; completedDirection.value = ''; direction.value = null }, {flush:'sync'})
function revalidate() {
  if (flow) void flow.revalidate()
  if (!connecting.value && !connected.value) void loadProgress()
}
onMounted(() => {
  void loadDirection()
  window.addEventListener('pagehide', stop)
  window.addEventListener('focus', revalidate)
})
onBeforeUnmount(() => {
  active = false
  clearTimeout(retry)
  window.removeEventListener('pagehide', stop)
  window.removeEventListener('focus', revalidate)
  if (flow) flow.dispose()
})
</script>

<template>
  <main id="main" class="page" tabindex="-1">
    <RouterLink :to="{name:'workspace'}">返回工作台</RouterLink>
    <h1>方向诊断</h1>
    <p v-if="fixtureOnly">本次演练使用虚构的 Spring Boot 订单项目与两段合成语音，MiMo 会根据你选择的回答追问。请使用已提交示例项目的测试账号，开始后会预留测试积分。</p>
    <details v-if="fixtureOnly && !connected"><summary>准备示例项目</summary>
      <p>选择 Java 后端开发，在简历的项目经历中填写以下项目背景并提交。</p>
      <blockquote>虚构练习：用 Spring Boot 实现订单查询与创建接口，练习参数校验和数据库索引。</blockquote>
    </details>
    <p v-if="!fixtureOnly">本地实验使用麦克风和合成回复。开始后会预留测试积分，请使用测试账号。</p>
    <p v-if="direction">当前方向：{{ direction.directionTitle }}</p>
    <RouterLink v-else :to="{name:'career-direction'}">选择求职方向</RouterLink>
    <fieldset v-if="!fixtureOnly" :disabled="connecting || connected">
      <legend>诊断方式</legend>
      <label><input v-model="mode" type="radio" value="PHONE" @change="loadProgress('PHONE')"> 电话</label>
      <label><input v-model="mode" type="radio" value="VIDEO" @change="loadProgress('VIDEO')"> 视频</label>
    </fieldset>
    <p v-if="mode === 'VIDEO'">浏览器在本机采样一帧后关闭摄像头，只发送亮度和肩部构图分类。请单人正对镜头，头部和双肩入镜。无法可靠识别时会显示“肩部构图未评估”。这些建议不计入能力或岗位匹配。</p>
    <p role="status">{{ status }}</p>
    <RouterLink v-if="completedDirection" :to="{ name: 'direction-diagnosis-report', params: { directionId: completedDirection } }">查看诊断报告与个人学习路线</RouterLink>
    <template v-if="!connected && saved">
      <p>已保存 {{ saved.revision }} 轮。{{ saved.summary }}</p>
      <p>当前问题：{{ saved.question }}</p>
      <p v-if="saved.status === 'REVIEW'">本次通话的费用待核实，请查看积分记录。</p>
      <p v-else-if="saved.status === 'ACTIVE'">正在等待当前连接结束。</p>
    </template>
    <button v-if="!connected" class="button button-primary" :disabled="!direction || connecting || !loadedProgress || (!!saved && saved.status !== 'PAUSED')" @click="begin">
      {{ fixtureOnly ? '开始合成语音诊断' : (saved ? '继续' : '开始') + (mode === 'VIDEO' ? '视频诊断' : '电话诊断') }}
    </button>
    <template v-if="connected && flow">
      <CallCreditStatus v-if="account" :owner="account.id" stage="DIAGNOSIS" />
      <p aria-label="当前问题">{{ question }}</p>
      <template v-if="fixtureOnly">
        <p v-if="waiting" role="status">正在分析所选回答…</p>
        <button class="button" :disabled="waiting || submittedFixtures.includes('sql-index')" @click="submitFixture('sql-index')">使用联合索引</button>
        <button class="button" :disabled="waiting || submittedFixtures.includes('request-validation')" @click="submitFixture('request-validation')">检查参数校验</button>
      </template>
      <template v-else>
        <p>每次说话控制在 10 秒内。</p>
        <button class="button" @click="flow.startTurn">开始说话</button>
        <button class="button" @click="flow.endTurn">结束说话</button>
      </template>
      <button class="button button-primary" :disabled="fixtureOnly && (waiting || !submittedFixtures.length)" @click="flow.complete">完成诊断</button>
    </template>
    <button v-if="connecting || connected" class="button" @click="stop">{{ connected && !fixtureOnly ? '暂停诊断' : '断开' }}</button>
    <p><RouterLink :to="{name:'credits'}">查看积分记录</RouterLink></p>
  </main>
</template>
