<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api, errorMessage } from '../api'
import { syncHintDrafts, isHintDirty } from '../hintDrafts.mjs'
interface Job { id: number; sourceId: string; title: string; requirements: string; sourceUrl: string; verifiedAt: string }
interface Requirement { capabilityId: string | null; title: string; sourceText: string }
interface Match { status: string; jobVersion: number; evidenceVersion: number; evidenceDigest: string | null; updatedAt: string | null; result: { percent: number | null; matched: { requirement: Requirement; evidenceId: number; sourceType: string; sourceId: string }[]; pending: Requirement[]; missing: Requirement[] } }
interface Entry { job: Job; match: Match }
type HintKey = 'graduation' | 'location' | 'startTime' | 'duration'
interface Hint { jobId: number; field: HintKey; jobVersion: number; jobText: string; userValue: string; revision: number; result: string }
const hintFields: { key: HintKey; label: string }[] = [{ key: 'graduation', label: '毕业届别（四位年份）' }, { key: 'location', label: '地点' }, { key: 'startTime', label: '到岗时间' }, { key: 'duration', label: '实习时长' }]
const hints = ref<Hint[]>([])
const hintsLoading = ref(true)
const hintError = ref('')
const savingHints = ref<Record<string, boolean>>({})
const hintDrafts = ref<Record<string, string>>({})
const hintBaseline = ref<Record<string, string>>({})
function hintKey(jobId: number, field: HintKey) { return `${jobId}:${field}` }
function hintFor(jobId: number, field: HintKey) { return hints.value.find(h => h.jobId === jobId && h.field === field) }
async function loadHints() {
  hintsLoading.value = true
  try { hints.value = await api<Hint[]>('/applications/condition-hints'); const synced = syncHintDrafts(hints.value, hintDrafts.value, hintBaseline.value); hintDrafts.value = synced.drafts; hintBaseline.value = synced.baseline; hintError.value = '' }
  catch (e) { hintError.value = errorMessage(e) }
  finally { hintsLoading.value = false }
}
async function saveHint(jobId: number, jobVersion: number, field: HintKey) {
  const key = hintKey(jobId, field)
  savingHints.value[key] = true
  try {
    await api(`/applications/${jobId}/condition-hints/${field}`, 'PUT', { jobVersion, revision: hintFor(jobId, field)?.revision ?? 0, userValue: hintDrafts.value[key] ?? '' })
    hintBaseline.value[key] = hintDrafts.value[key] ?? ''
    const previous = hintFor(jobId, field)
    if (previous) previous.result = 'UNKNOWN'
    await loadHints()
  } catch (e) { hintError.value = errorMessage(e) }
  finally { savingHints.value[key] = false }
}
interface Application { jobId: number; favorite: boolean; status: string | null }
interface ResumeVersion { version: number; submittedAt: string }
interface Analysis { percent: number | null; findings: { requirement: string; status: string; evidenceIds: number[]; resumeQuote: string }[] }
interface Options { pointsPerAnalysis: number; dailyLimit: number }
const analysisOptions = ref<Options | null>(null)
const analyses = ref<Record<number, Analysis>>({})
const analyzing = ref<number | null>(null)
let scanning = false
const attempted = new Map<string, number>()
const failedAnalyses = ref<Record<number, string>>({})
const applications = ref<Application[]>([])
const versions = ref<ResumeVersion[]>([])
const selectedVersion = ref<number | undefined>()
const statuses: Record<string, string> = { INTERESTED: '感兴趣', APPLIED: '已投递', INTERVIEW: '面试中', OFFER: '已获录用', REJECTED: '未通过', WITHDRAWN: '已撤回' }
const entries = ref<Entry[]>([])
const sortedEntries = computed(() => [...entries.value].sort((a, b) => {
  const left = analyses.value[a.job.id]?.percent
  const right = analyses.value[b.job.id]?.percent
  return left == null ? (right == null ? 0 : 1) : right == null ? -1 : right - left
}))
function snapshotKey(entry: Entry) {
  const latestResume = versions.value.reduce((max, item) => Math.max(max, item.version), 0)
  return `${entry.job.id}:${entry.match.jobVersion}:${entry.match.evidenceVersion}:${entry.match.evidenceDigest}:${latestResume}`
}
async function scan() {
  if (scanning || !analysisOptions.value || analysisOptions.value.dailyLimit <= 0) return
  scanning = true
  try {
    for (const entry of entries.value) {
      if (entry.match.status === 'DIAGNOSIS_REQUIRED') continue
      const key = snapshotKey(entry)
      if ((attempted.get(key) ?? 0) > Date.now() - 30 * 1000) continue
      attempted.set(key, Date.now())
      analyzing.value = entry.job.id
      delete failedAnalyses.value[entry.job.id]
      try {
        const result = await api<Analysis>(`/jobs/personal-analysis/${entry.match.jobVersion}`, 'POST')
        const current = entries.value.find(item => item.job.id === entry.job.id)
        if (current && snapshotKey(current) === key) { analyses.value[entry.job.id] = result; delete failedAnalyses.value[entry.job.id] }
      } catch (e) {
        const current = entries.value.find(item => item.job.id === entry.job.id)
        if (current && snapshotKey(current) === key) failedAnalyses.value[entry.job.id] = errorMessage(e)
      }
    }
  } finally { analyzing.value = null; scanning = false }
}
function retryAnalysis(entry: Entry) {
  attempted.delete(snapshotKey(entry))
  delete failedAnalyses.value[entry.job.id]
  void scan()
}
async function favorite(jobId: number) {
  try { await api(`/applications/${jobId}/favorite`, 'PUT', { enabled: !applications.value.find(a => a.jobId === jobId)?.favorite }); applications.value = await api<Application[]>('/applications') } catch (e) { message.value = errorMessage(e) }
}
async function progress(jobId: number, event: Event) {
  const status = (event.target as HTMLSelectElement).value
  if (!status) return
  try { await api(`/applications/${jobId}/progress`, 'PUT', { status, requestId: crypto.randomUUID() }); applications.value = await api<Application[]>('/applications') } catch (e) { message.value = errorMessage(e) }
}

const loading = ref(true)
const message = ref('')
let timer: ReturnType<typeof setInterval> | undefined
async function load() {
  try {
    const [fresh, latestVersions] = await Promise.all([api<Entry[]>('/jobs/matches'), api<ResumeVersion[]>('/resume/versions')])
    const oldKeys = new Map(entries.value.map(entry => [entry.job.id, snapshotKey(entry)]))
    versions.value = latestVersions
    for (const item of fresh) if (oldKeys.get(item.job.id) !== snapshotKey(item)) { delete analyses.value[item.job.id]; delete failedAnalyses.value[item.job.id] }
    entries.value = fresh
    void scan()
  } catch (e) { message.value = errorMessage(e) } finally { loading.value = false }
}
onMounted(() => { void loadHints(); void api<Options>('/jobs/personal-analysis/options').then(v => { analysisOptions.value = v; void scan() }).catch(() => {}); void api<Application[]>('/applications').then(v => applications.value = v).catch(e => message.value = errorMessage(e)); void load(); timer = setInterval(() => void load(), 15000) })
onUnmounted(() => { if (timer) clearInterval(timer) })
</script>
<template>
  <main id="main" tabindex="-1" class="page-shell">
    <RouterLink to="/workspace">返回工作台</RouterLink>
    <h1>岗位</h1>
    <p v-if="analysisOptions && analysisOptions.dailyLimit > 0">岗位综合分析自动使用最近提交的简历和当前能力证据；每个新岗位与材料快照最多预留 {{ analysisOptions.pointsPerAnalysis }} 积分；无可核验评分时释放预留，相同快照不重复扣费，每 24 小时最多 {{ analysisOptions.dailyLimit }} 次。</p>
    <label>选择简历版本 <select v-model="selectedVersion"><option :value="undefined">请选择</option><option v-for="v in versions" :key="v.version" :value="v.version">版本 {{ v.version }}</option></select></label>
    <RouterLink v-if="selectedVersion" :to="{ name: 'resume-final', query: { version: selectedVersion } }">查看或导出所选简历</RouterLink>
    <p v-if="message" role="alert">{{ message }}</p>
    <p v-if="loading">正在加载岗位…</p>
    <p v-else-if="!entries.length && !message">暂无已收录岗位。</p>
    <article v-for="{ job, match } in sortedEntries" :key="job.id">
      <h2>{{ job.title }}</h2>
      <p>来源：{{ job.sourceId }} · 核验于 {{ new Date(job.verifiedAt).toLocaleString('zh-CN') }}</p>
      <p v-if="match.status === 'DIAGNOSIS_REQUIRED'">完成首次诊断后查看能力证据覆盖率。</p>
      <p v-else-if="match.result.percent !== null">AI 估算的能力证据覆盖率：{{ match.result.percent }}% · 岗位版本 {{ match.jobVersion }}</p>
      <p v-else-if="match.status === 'ESTIMATE'">岗位要求与能力证据的关联尚待核验，无法计算覆盖率。</p>
      <p v-else-if="match.status === 'UNVERIFIED'">岗位要求尚待核验，暂无法计算匹配度。</p>
      <p v-else-if="match.status === 'FAILED'">岗位要求暂时无法处理。</p>
      <p v-else-if="match.status === 'READY'">暂无足够的岗位能力要求，无法计算匹配度。</p>
      <p v-else-if="match.status === 'PROCESSING'">正在处理岗位要求…</p>
      <p v-else>岗位要求等待核验，暂无法计算匹配度。</p>
      <p v-if="match.status === 'ESTIMATE' && match.result.percent !== null">该比例基于 AI 提取和映射的能力要求，可能遗漏或误判，仅供参考，不代表综合岗位匹配。地点、毕业届别、到岗时间及实习时长未计入。</p>
      <p v-else-if="match.status === 'ESTIMATE'">以下要求和证据关联由 AI 提取，可能遗漏或误判，尚待核验。地点、毕业届别、到岗时间和实习时长请以岗位原文为准。</p>
      <details v-if="match.status === 'ESTIMATE'">
        <summary>查看能力证据依据</summary>
        <p v-for="item in match.result.matched" :key="item.evidenceId">AI 映射到通过证据：{{ item.requirement.title }}（岗位原文：{{ item.requirement.sourceText }}；证据：{{ item.sourceType }} / {{ item.sourceId }}）</p>
        <p v-for="item in match.result.pending" :key="item.sourceText">待验证：{{ item.title }}（{{ item.sourceText }}）</p>
        <p v-for="item in match.result.missing" :key="item.sourceText">AI 未找到通过证据，关联待核验：{{ item.title }}（{{ item.sourceText }}）</p>
      </details>
      <template v-if="analysisOptions && analysisOptions.dailyLimit > 0 && match.status !== 'DIAGNOSIS_REQUIRED'">
        <p v-if="analyzing === job.id">正在分析综合匹配…</p>
        <p v-if="failedAnalyses[job.id]" role="alert">{{ failedAnalyses[job.id] }}</p>
        <button v-if="failedAnalyses[job.id]" type="button" :disabled="analyzing !== null" @click="retryAnalysis({ job, match })">重试分析</button>
        <div v-if="analyses[job.id]">
          <p v-if="analyses[job.id].percent !== null">AI 识别要求的证据覆盖率估算：{{ analyses[job.id].percent }}%。按 AI 提取的要求中有通过证据支持的比例计算；自述和待验证项不算通过。提取或映射可能遗漏或误判，请对照原文判断。</p><p v-else>要求覆盖或证据不足，无法计算覆盖率；请查看待验证项。</p>
          <p v-for="finding in analyses[job.id].findings" :key="finding.requirement">{{ finding.requirement }} · {{ ({ SUPPORTED: 'AI 关联通过证据，关联待核验', SELF_REPORTED: '简历自述，待验证', PENDING: '待验证', MISSING: '暂无依据' } as Record<string,string>)[finding.status] }}<span v-if="finding.evidenceIds.length"> · {{ finding.status === 'SUPPORTED' ? '通过证据' : '尚需练习的核验证据' }} <a v-for="id in finding.evidenceIds" :key="id" :href="`/api/jobs/personal-analysis/evidence/${id}`" target="_blank" rel="noopener noreferrer">{{ id }} </a></span><span v-if="finding.resumeQuote"> · 简历原文：{{ finding.resumeQuote }}</span></p>
        </div>
      </template>
      <p style="white-space: pre-wrap">{{ job.requirements }}</p>
      <fieldset :disabled="hintsLoading || !!hintError || Object.values(savingHints).some(Boolean)">
        <legend>条件提示</legend>
        <p>填写你的条件，与上方岗位原文对照。毕业年份仅在明确提取到单一年份时比较，其他情况待确认；提示不计入匹配度，也不阻止投递。</p>
        <div v-for="field in hintFields" :key="field.key">
          <label>{{ field.label }} <input v-model="hintDrafts[hintKey(job.id, field.key)]" maxlength="200" /></label>
          <button type="button" :disabled="savingHints[hintKey(job.id, field.key)]" @click="saveHint(job.id, match.jobVersion, field.key)">保存</button>
          <span v-if="isHintDirty(hintKey(job.id, field.key), hintDrafts, hintBaseline)">未保存，请保存后查看提示</span>
          <span v-else-if="hintFor(job.id, field.key)?.jobVersion !== match.jobVersion">待确认</span>
          <span v-else-if="hintFor(job.id, field.key)?.result === 'DIFFERENT'">与岗位毕业年份 {{ hintFor(job.id, field.key)?.jobText }} 不同，请核对原文</span>
          <span v-else-if="hintFor(job.id, field.key)?.result === 'MATCH'">与岗位毕业年份相同</span>
          <span v-else>待确认，请核对岗位原文</span>
        </div>
      </fieldset>
      <p v-if="hintError" role="alert">{{ hintError }} <button type="button" @click="loadHints()">重新加载条件提示</button></p>
      <button type="button" @click="favorite(job.id)">{{ applications.find(a => a.jobId === job.id)?.favorite ? '取消收藏' : '收藏' }}</button>
      <label>投递进度 <select :value="applications.find(a => a.jobId === job.id)?.status ?? ''" @change="progress(job.id, $event)"><option value="">未记录</option><option v-for="(label, value) in statuses" :key="value" :value="value">{{ label }}</option></select></label>
      <a :href="job.sourceUrl" target="_blank" rel="noopener noreferrer">查看来源并投递</a>
    </article>
  </main>
</template>
