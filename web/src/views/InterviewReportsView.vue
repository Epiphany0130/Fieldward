<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { api, errorMessage } from '../api'
import { account } from '../session'
import type { SideChat } from '../mentor'

interface Topic { question: string; answerHighlights: string; feedback: string }
interface Report { sessionId: string; target: string; summary: string; topics: Topic[] }
const reports = ref<Report[]>([])
const loading = ref(true)
const error = ref('')
const busy = ref(false)
const router = useRouter()
async function load() {
  const owner = account.value?.id
  reports.value = []; error.value = ''; loading.value = true
  try {
    const result = await api<Report[]>('/interview-reports')
    if (account.value?.id === owner) reports.value = result
  } catch (e) { if (account.value?.id === owner) error.value = errorMessage(e) }
  finally { if (account.value?.id === owner) loading.value = false }
}
async function open(report: Report, index: number) {
  if (!account.value || busy.value) return
  const owner = account.value.id
  busy.value = true; error.value = ''
  try {
    const side = await api<SideChat>(`/interview-reports/${encodeURIComponent(report.sessionId)}/topics/${index}/chat`, 'POST', { accountId: owner })
    if (account.value?.id === owner) await router.push({ name: 'workspace', query: { side: side.id } })
  } catch (e) { if (account.value?.id === owner) error.value = errorMessage(e) }
  finally { busy.value = false }
}
onMounted(load)
watch(() => account.value?.id, load)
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
