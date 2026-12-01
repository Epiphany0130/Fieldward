<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { api, errorMessage } from '../api'
import { account } from '../session'
import type { SideChat } from '../mentor'
import { createInterviewOwnerState } from '../interviewOwnerState.mjs'

interface Topic { question: string; answerHighlights: string; feedback: string }
interface Report { sessionId: string; target: string; summary: string; topics: Topic[] }
const reports = ref<Report[]>([])
const loading = ref(true)
const error = ref('')
const busy = ref(false)
const router = useRouter()
const state = createInterviewOwnerState<Report[], SideChat>(() => account.value?.id, {
  reset: () => { reports.value = []; error.value = ''; loading.value = false; busy.value = false },
  loading: value => { loading.value = value; if (value) error.value = '' },
  loaded: result => { reports.value = result },
  failed: e => { error.value = errorMessage(e) },
  busy: value => { busy.value = value; if (value) error.value = '' },
  opened: side => router.push({ name: 'workspace', query: { side: side.id } }).then(() => {}),
})
async function open(report: Report, index: number) {
  await state.open(owner => api<SideChat>(`/interview-reports/${encodeURIComponent(report.sessionId)}/topics/${index}/chat`, 'POST', { accountId: owner }))
}
watch(() => account.value?.id, () => {
  state.reset()
  if (account.value) void state.load(() => api<Report[]>('/interview-reports'))
}, { flush: 'sync', immediate: true })
onBeforeUnmount(() => state.reset())
</script>

<template>
  <main id="main" tabindex="-1" class="page interview-reports">
    <RouterLink :to="{ name: 'workspace' }">返回工作台</RouterLink>
    <h1>我的面经</h1>
    <p v-if="loading" role="status">正在读取面经…</p>
    <p v-if="error" class="notice notice-error" role="alert">{{ error }}</p>
    <p v-if="!loading && !error && !reports.length">还没有保存的面经。</p>
    <article v-for="report in reports" :key="report.sessionId" class="surface report">
      <h2>{{ report.target }}</h2>
      <p>{{ report.summary }}</p>
      <section v-for="(topic, index) in report.topics" :key="index" class="topic">
        <h3>{{ topic.question }}</h3>
        <p>回答要点：{{ topic.answerHighlights }}</p>
        <p>反馈：{{ topic.feedback }}</p>
        <button class="button button-primary" type="button" :disabled="busy" @click="open(report, index)">在旁聊中复习</button>
      </section>
    </article>
  </main>
</template>

<style scoped>
.interview-reports { width: min(100% - 2rem, 65rem); }
.report { padding: 1.25rem; margin: 1rem 0; }
.topic { border-top: 1px solid var(--border); padding: .75rem 0; }
.topic p { line-height: 1.6; }
</style>
