<script setup lang="ts">
import { ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { api, errorMessage } from '../api'
import { account } from '../session'

interface OriginalMessage {
  accountId: string
  id: string
  threadTitle: string | null
  studentMessage: string
  createdAt: string
}
const route = useRoute()
const original = ref<OriginalMessage>()
const error = ref('')
const date = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
watch(() => [account.value?.id, String(route.params.id)] as const, async ([owner, id], _, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  original.value = undefined
  error.value = ''
  if (!owner) return
  if (!/^[1-9]\d{0,18}$/.test(id)) { error.value = '找不到这条原始留言。'; return }
  try {
    const result = await api<OriginalMessage>('/mentor/turns/' + id + '/source')
    if (!current) return
    if (result.accountId !== owner || result.id !== id) { error.value = '当前账号或留言已变更。'; return }
    original.value = result
  } catch (cause) { if (current) error.value = errorMessage(cause) }
}, { immediate: true, flush: 'sync' })
</script>

<template>
  <main id="main" class="page" tabindex="-1">
    <RouterLink :to="{ name: 'workspace' }">返回工作台</RouterLink>
    <h1>原始留言</h1>
    <p v-if="error" role="alert">{{ error }}</p>
    <article v-else-if="original" class="surface">
      <p>{{ original.threadTitle ? '旁聊 · ' + original.threadTitle : 'Mentor 主对话' }} · <time :datetime="original.createdAt">{{ date.format(new Date(original.createdAt)) }}</time></p>
      <p class="original-text">{{ original.studentMessage }}</p>
    </article>
    <p v-else role="status">正在读取留言…</p>
  </main>
</template>

<style scoped>
article { padding: 1.25rem; }
.original-text { white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
