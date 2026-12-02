<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { errorMessage } from '../api'
import { readDirectionRoute, type RouteSnapshot } from '../directionRoute'
import { account } from '../session'

const route = useRoute()
const snapshot = ref<RouteSnapshot>()
const error = ref('')
const titles = computed(() => new Map(snapshot.value?.capabilities.map(item => [item.capabilityId, item.title])))
const conclusions: Record<string, string> = { PASSED: '已通过', NEEDS_PRACTICE: '需练习', PENDING: '待验证' }
watch(() => [account.value?.id, String(route.params.directionId)] as const, async ([owner, direction], _, onCleanup) => {
  snapshot.value = undefined
  error.value = ''
  if (!owner) return
  let current = true
  onCleanup(() => { current = false })
  try {
    const value = await readDirectionRoute(owner, direction)
    if (current) snapshot.value = value
  } catch (e) {
    if (current) error.value = errorMessage(e)
  }
}, {immediate:true, flush:'sync'})
</script>

<template>
  <main id="main" class="page diagnosis-report" tabindex="-1">
    <RouterLink :to="{name:'workspace'}">返回工作台</RouterLink>
    <h1>方向诊断报告</h1>
    <section v-if="snapshot?.diagnosis" aria-label="诊断报告" class="surface topic">
      <h2>{{ snapshot.directionTitle }} · 最近一次诊断</h2>
      <p>{{ snapshot.diagnosis.summary }}</p>
      <template v-if="snapshot.diagnosis.findings.length">
        <h3>能力结论与回答要点</h3>
        <ul><li v-for="finding in snapshot.diagnosis.findings" :key="finding.capabilityId">
          {{ titles.get(finding.capabilityId) ?? finding.capabilityId }} · {{ conclusions[finding.outcome] }}。{{ finding.highlight }}
        </li></ul>
      </template>
      <h3>待验证能力</h3>
      <p>{{ snapshot.diagnosis.pending.map(id => titles.get(id) ?? id).join('、') || '本次诊断没有列出待验证能力。' }}</p>
      <h3>画面反馈</h3><p>{{ snapshot.diagnosis.presentation }}</p>
      <h3>建议学习任务</h3>
      <ol v-if="snapshot.diagnosis.routeTasks.length"><li v-for="(task, index) in snapshot.diagnosis.routeTasks" :key="index">{{ task }}</li></ol>
      <p v-else>可以在个人学习路线中自由选课。</p>
      <RouterLink class="button button-primary" :to="{ name: 'learning-route', params: { directionId: snapshot.directionId } }">进入个人学习路线</RouterLink>
    </section>
    <p v-else-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!snapshot" role="status">正在读取诊断报告…</p>
    <p v-else>这个方向当前没有可展示的诊断报告。
      <RouterLink :to="{name:'learning-route',params:{directionId:snapshot.directionId}}">浏览方向基础课程</RouterLink>
    </p>
  </main>
</template>

<style scoped>
.diagnosis-report { width: min(100% - 2rem, 48rem); }
.diagnosis-report section { padding: 1.25rem; line-height: 1.6; }
.diagnosis-report .button { display: inline-block; margin-top: .75rem; }
</style>
