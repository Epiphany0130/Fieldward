<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, api, errorMessage } from '../api'
import type { MentorMaterials, MentorTurn } from '../mentor'

const props = defineProps<{ accountId: string; turns: MentorTurn[]; earlier: boolean; busy: boolean }>()
const emit = defineEmits<{ preview: [selection: string[]]; close: []; earlier: []; expired: [] }>()
const materials = ref<MentorMaterials>()
const selection = ref<string[]>([])
const loading = ref(false)
const error = ref('')
const options = computed(() => {
  const history = props.turns.filter(turn => turn.studentMessage !== null && turn.status !== 'STREAMING')
  const rows = history.slice().reverse().flatMap(turn => [
    { value: '对话 #' + turn.id, label: '原始对话 · ' + turn.studentMessage?.slice(0, 85) },
    { value: '本轮记忆 #' + turn.id, label: '本轮记忆 · ' + turn.studentMessage?.slice(0, 85) },
  ])
  for (const file of materials.value?.files.items ?? []) rows.push({ value: '附件 #' + file.id, label: '附件 · ' + file.name })
  for (const resume of materials.value?.resumes.items ?? []) rows.push({
    value: '简历 #' + resume.version, label: '简历 · 第 ' + resume.version + ' 版' + (resume.fileName ? ' · ' + resume.fileName : ''),
  })
  return rows
})

async function load(section?: 'files' | 'resumes') {
  if (loading.value) return
  const current = materials.value
  const cursor = section && current?.[section].nextBefore
  const query = cursor ? '?' + new URLSearchParams({ [section === 'files' ? 'beforeFile' : 'beforeResume']: cursor }) : ''
  loading.value = true
  error.value = ''
  try {
    const next = await api<MentorMaterials>('/mentor/materials' + query)
    if (next.accountId !== props.accountId) throw new ApiError(403, '登录账号已变更，请刷新页面。')
    if (!current || !section) materials.value = next
    else if (section === 'files') current.files = { ...next.files, items: [...current.files.items, ...next.files.items] }
    else current.resumes = { ...next.resumes, items: [...current.resumes.items, ...next.resumes.items] }
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) emit('expired')
    else error.value = errorMessage(cause)
  } finally { loading.value = false }
}
onMounted(() => void load())
</script>

<template>
  <fieldset class="forget-picker">
    <legend>选择遗忘范围</legend>
    <div class="choices">
      <label v-for="item in options" :key="item.value">
        <input v-model="selection" type="checkbox" :value="item.value"
               :disabled="busy || (!selection.includes(item.value) && selection.length >= 12)" />
        <span>{{ item.label }}（{{ item.value }}）</span>
      </label>
    </div>
    <p v-if="error" class="notice notice-error" role="alert">{{ error }} <button type="button" @click="load()">重新加载资料</button></p>
    <p v-else-if="loading" role="status">正在读取资料…</p>
    <p v-else-if="!options.length">暂无可选资料。</p>
    <div class="actions">
      <button v-if="earlier" type="button" class="button button-quiet" :disabled="busy" @click="emit('earlier')">更多对话</button>
      <button v-if="materials?.files.nextBefore" type="button" class="button button-quiet" :disabled="loading" @click="load('files')">更多附件</button>
      <button v-if="materials?.resumes.nextBefore" type="button" class="button button-quiet" :disabled="loading" @click="load('resumes')">更多版本</button>
      <button type="button" class="button button-quiet" @click="emit('close')">关闭选择</button>
      <button type="button" class="button button-primary" :disabled="!selection.length || busy"
              @click="emit('preview', selection)">预览所选范围</button>
    </div>
  </fieldset>
</template>

<style scoped>
.forget-picker { min-width: 0; margin: .4rem .9rem .8rem; padding: .7rem; border: 1px solid var(--outline); border-radius: .65rem; }
.choices { max-height: 16rem; overflow: auto; }
.choices label { display: flex; align-items: start; gap: .5rem; padding: .35rem 0; overflow-wrap: anywhere; }
.choices input { flex: none; width: auto; margin-top: .3rem; }
.actions { display: flex; gap: .5rem; flex-wrap: wrap; margin-top: .65rem; }
</style>
