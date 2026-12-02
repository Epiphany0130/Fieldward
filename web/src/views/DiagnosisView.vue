<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api, errorMessage } from '../api'
import type { CareerState } from '../career'
import CallCreditStatus from '../components/CallCreditStatus.vue'
import { account } from '../session'
import { diagnosisPort } from '../diagnosisConfig'
import { browserDiagnosis } from '../localDiagnosis.mjs'

const direction = ref<CareerState['current']>(null)
const status = ref('')
const completedDirection = ref('')
const connected = ref(false)
const connecting = ref(false)
let active = true
const flow = diagnosisPort && browserDiagnosis({
  port: diagnosisPort,
  onCompleted: () => { if (active && direction.value) completedDirection.value = direction.value.directionId },
  onInvalidated: () => window.location.reload(),
  getAccount: () => account.value?.id,
  onState(text, ready) { if (active) { status.value = text; connected.value = ready } },
})
async function loadDirection() {
  const owner = account.value?.id
  try {
    const state = await api<CareerState>('/career')
    if (active && owner === account.value?.id && state.accountId === owner) direction.value = state.current
  } catch (error) {
    if (active && owner === account.value?.id) status.value = errorMessage(error)
  }
}
async function begin() {
  if (!flow || !direction.value || connecting.value || connected.value) return
  completedDirection.value = ''
  connecting.value = true
  try { await flow.start(direction.value.directionId) }
  finally { connecting.value = false }
}
function stop() { flow && flow.stop() }
watch(() => account.value?.id, () => { stop(); completedDirection.value = ''; direction.value = null }, {flush:'sync'})
function revalidate() { if (flow) void flow.revalidate() }
onMounted(() => {
  void loadDirection()
  window.addEventListener('pagehide', stop)
  window.addEventListener('focus', revalidate)
})
onBeforeUnmount(() => {
  active = false
  window.removeEventListener('pagehide', stop)
  window.removeEventListener('focus', revalidate)
  if (flow) flow.dispose()
})
</script>

<template>
  <main id="main" class="page" tabindex="-1">
    <RouterLink :to="{name:'workspace'}">返回工作台</RouterLink>
    <h1>电话诊断</h1>
    <p>本地实验使用麦克风和合成回复。开始后会预留测试积分，请使用测试账号。</p>
    <p v-if="direction">当前方向：{{ direction.directionTitle }}</p>
    <RouterLink v-else :to="{name:'career-direction'}">选择求职方向</RouterLink>
    <p role="status">{{ status }}</p>
    <RouterLink v-if="completedDirection" :to="{ name: 'direction-diagnosis-report', params: { directionId: completedDirection } }">查看诊断报告与个人学习路线</RouterLink>
    <button v-if="!connected" class="button button-primary" :disabled="!direction || connecting" @click="begin">开始电话诊断</button>
    <template v-if="connected && flow">
      <CallCreditStatus v-if="account" :owner="account.id" stage="DIAGNOSIS" />
      <p>请简短介绍一个练习项目，每次说话控制在 10 秒内。</p>
      <button class="button" @click="flow.startTurn">开始说话</button>
      <button class="button" @click="flow.endTurn">结束说话</button>
      <button class="button button-primary" @click="flow.complete">完成诊断</button>
    </template>
    <button v-if="connecting || connected" class="button" @click="stop">断开</button>
    <p><RouterLink :to="{name:'credits'}">查看积分记录</RouterLink></p>
  </main>
</template>
