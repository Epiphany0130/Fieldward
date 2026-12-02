<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, errorMessage } from '../api'
import { jobFreshnessLabel } from '../jobFreshness.mjs'
import { jobEvidenceRows } from '../jobEvidenceRows.mjs'
import { sourceDetails } from '../jobSourceDetails.mjs'
import { reassessmentLabel, jobReassessments, diagnosisReassessments, orderedReassessments, reassessmentTime } from '../challengeDisplay.mjs'
import { createJobLoadGuard } from '../jobLoadGuard.mjs'
import { account } from '../session'
import { scanForOwner } from '../jobScan.mjs'
import { syncHintDrafts, isHintDirty } from '../hintDrafts.mjs'
import { submitProgressSelection } from '../applicationProgressSelection.mjs'
import { mergeCachedAnalyses } from '../jobCachedAnalysis.mjs'
interface Job { id: number; sourceId: string; title: string; requirements: string; sourceUrl: string; verifiedAt: string; needsVerification: boolean }
interface Requirement { capabilityId: string | null; title: string; sourceText: string }
interface Match { status: string; jobVersion: number; evidenceVersion: number; evidenceDigest: string | null; updatedAt: string | null; result: { percent: number | null; matched: { requirement: Requirement; evidenceId: number; sourceType: string; sourceId: string }[]; pending: Requirement[]; missing: Requirement[] } }
interface Entry { job: Job; match: Match; personalAnalysis?: Analysis | null }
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
const challengeDraft = ref<Record<string, string>>({})
const challengeStatus = ref<Record<string, string>>({})
const challengeIds = new Map<string, string>()
const challengeBusy = ref<Record<string, boolean>>({})
interface JobChallenge { reassessedAt: string | null; verificationQuestion: string | null; parentChallengeId: number | null; reassessmentRelation: string | null; verificationOutcome: string | null; verificationFeedback: string | null; verificationEvidenceId: number | null; diagnosisSessionId: string | null; verificationId: number | null; assessmentId: number | null; reportExcerpt: string | null; id: number; jobVersionId: number | null; capabilityId: string | null; requirementTitle: string | null; requirementText: string | null; explanation: string; status: string; originalRequirementCapabilityId: string | null }
const jobChallenges = ref<JobChallenge[]>([])
const allChallenges = ref<JobChallenge[]>([])
const challengeLoadError = ref('')
interface DiagnosisReport { sessionId: string; directionId: string; summary: string; findings: { highlight: string; capabilityId: string }[] }
const diagnoses = ref<DiagnosisReport[]>([])
const diagnosisSession = ref('')
const diagnosisExcerpt = ref('')
const diagnosisReason = ref('')
const diagnosisMessage = ref('')
let diagnosisRequest = ''
async function submitDiagnosisChallenge() {
  if (!account.value || !diagnosisSession.value || !diagnosisExcerpt.value || !diagnosisReason.value.trim()) return
  const owner=account.value.id, epoch=challengeOwnerEpoch
  diagnosisRequest ||= crypto.randomUUID()
  try {
    await api('/mentor/challenges/diagnosis-reports','POST',{accountId:owner,requestId:diagnosisRequest,sessionId:diagnosisSession.value,excerpt:diagnosisExcerpt.value,explanation:diagnosisReason.value})
    if(account.value?.id !== owner || epoch !== challengeOwnerEpoch) return
    diagnosisRequest=''; diagnosisMessage.value='已记录。请在下方选择能力并核验；原诊断仍保留。'; await loadJobChallenges(owner,epoch)
  } catch(e) { if(account.value?.id === owner && epoch === challengeOwnerEpoch) diagnosisMessage.value=errorMessage(e) }
}
const catalog = ref<{ id: string; title: string }[]>([])
const chosenCapabilities = ref<Record<number, string>>({})
async function selectChallengeCapability(c: JobChallenge) {
  if (!account.value || !chosenCapabilities.value[c.id]) return
  const owner=account.value.id, epoch=challengeOwnerEpoch
  challengeBusy.value[String(c.id)]=true
  try {
    await api(`/mentor/challenges/${c.id}/capability`, 'POST', { accountId: owner, capabilityId: chosenCapabilities.value[c.id] })
    if(account.value?.id === owner && epoch === challengeOwnerEpoch) await loadJobChallenges(owner,epoch)
  } catch(e) { if(account.value?.id === owner && epoch === challengeOwnerEpoch) challengeStatus.value[`choice:${c.id}`]=errorMessage(e) }
  finally { if(epoch === challengeOwnerEpoch) challengeBusy.value[String(c.id)]=false }
}
const verification = ref<{ challengeId: number; questionId: number; question: string }>()
const verificationAnswer = ref('')
const verificationResult = ref('')
async function loadJobChallenges(owner: string, epoch: number) {
  try { const items = await api<JobChallenge[]>('/mentor/challenges'); if (account.value?.id === owner && challengeOwnerEpoch === epoch) { allChallenges.value = items; jobChallenges.value = items.filter(c => c.jobVersionId !== null || c.assessmentId !== null || c.diagnosisSessionId !== null); challengeLoadError.value = '' } }
  catch { if (account.value?.id === owner && challengeOwnerEpoch === epoch) challengeLoadError.value = '后续核验结果加载失败，显示的结果可能不是最新。' }
}
async function verifyChallenge(c: JobChallenge) {
  if (!account.value || !c.capabilityId || challengeBusy.value[String(c.id)]) return
  const owner=account.value.id, epoch=challengeOwnerEpoch, key=`job-challenge:${owner}:${c.id}`
  const requestId=sessionStorage.getItem(key) || crypto.randomUUID(); sessionStorage.setItem(key,requestId)
  challengeBusy.value[String(c.id)] = true; verification.value=undefined; verificationResult.value=''; verificationAnswer.value=''
  try {
    await api(`/learning/topics/${encodeURIComponent(c.capabilityId)}`, 'POST', { accountId: owner })
    if (account.value?.id !== owner || epoch !== challengeOwnerEpoch) return
    const q=await api<{ id: number; question: string }>(`/learning/topics/${encodeURIComponent(c.capabilityId)}/verifications`, 'POST', { accountId: owner, requestId, challengeId: c.id })
    if (account.value?.id === owner && epoch === challengeOwnerEpoch) verification.value={ challengeId: c.id, questionId: q.id, question: q.question }
  } catch(e) { if (account.value?.id === owner && epoch === challengeOwnerEpoch) verificationResult.value=errorMessage(e) }
  finally { if(epoch === challengeOwnerEpoch) challengeBusy.value[String(c.id)] = false }
}
async function reassessChallenge(c: JobChallenge) {
  if (!account.value || challengeBusy.value[String(c.id)]) return
  const owner=account.value.id, epoch=challengeOwnerEpoch
  challengeBusy.value[String(c.id)]=true
  try {
    await api(`/mentor/challenges/${c.id}/reassessment`, 'POST', { accountId: owner })
    if (account.value?.id === owner && epoch === challengeOwnerEpoch) await loadJobChallenges(owner,epoch)
  } catch(e) { if (account.value?.id === owner && epoch === challengeOwnerEpoch) challengeStatus.value[`revision:${c.id}`]=errorMessage(e) }
  finally { if (epoch === challengeOwnerEpoch) challengeBusy.value[String(c.id)]=false }
}
async function followupChallenge(c: JobChallenge) {
  if (!account.value || challengeBusy.value[String(c.id)]) return
  const owner=account.value.id, epoch=challengeOwnerEpoch, key=`challenge-followup:${owner}:${c.id}`
  const requestId=sessionStorage.getItem(key) || crypto.randomUUID()
  sessionStorage.setItem(key, requestId); challengeBusy.value[String(c.id)]=true
  let child: JobChallenge | undefined
  try {
    child=await api<JobChallenge>(`/mentor/challenges/${c.id}/followup`, 'POST', {accountId:owner,requestId})
    if (account.value?.id !== owner || epoch !== challengeOwnerEpoch) return
    sessionStorage.removeItem(key); await loadJobChallenges(owner,epoch)
  } catch(e) { if (account.value?.id === owner && epoch === challengeOwnerEpoch) challengeStatus.value[`revision:${c.id}`]=errorMessage(e) }
  finally { if (epoch === challengeOwnerEpoch) challengeBusy.value[String(c.id)]=false }
  if (child && account.value?.id === owner && epoch === challengeOwnerEpoch) await verifyChallenge(child)
}
async function answerChallenge() {
  if (!account.value || !verification.value || !verificationAnswer.value.trim()) return
  const owner=account.value.id, epoch=challengeOwnerEpoch, current=verification.value
  challengeBusy.value[String(current.challengeId)]=true
  try {
    const result=await api<{ outcome: string; feedback: string }>(`/learning/verifications/${current.questionId}/answer`,'POST',{accountId:owner,answer:verificationAnswer.value})
    if (account.value?.id !== owner || epoch !== challengeOwnerEpoch) return
    verificationResult.value=(result.outcome === 'PASSED' ? '核验通过。' : '建议继续练习。') + result.feedback
    await loadJobChallenges(owner,epoch)
    if (account.value?.id === owner && epoch === challengeOwnerEpoch) await load()
  } catch(e) { if(account.value?.id === owner && epoch === challengeOwnerEpoch) verificationResult.value=errorMessage(e) }
  finally { if(epoch === challengeOwnerEpoch) challengeBusy.value[String(current.challengeId)]=false }
}
let challengeOwnerEpoch = 0
watch(() => account.value?.id, () => { challengeOwnerEpoch++; challengeLoadError.value = ''; challengeDraft.value = {}; challengeStatus.value = {}; challengeBusy.value = {}; challengeIds.clear(); jobChallenges.value = []; allChallenges.value = []; diagnoses.value = []; diagnosisSession.value=''; diagnosisExcerpt.value=''; diagnosisReason.value=''; diagnosisMessage.value=''; diagnosisRequest=''; catalog.value = []; chosenCapabilities.value = {}; verification.value = undefined; verificationResult.value = ''; verificationAnswer.value = ''; if (account.value) { const owner=account.value.id, epoch=challengeOwnerEpoch; void loadJobChallenges(owner,epoch); void api<DiagnosisReport[]>('/mentor/diagnosis-reports').then(items => { if(account.value?.id === owner && challengeOwnerEpoch === epoch) diagnoses.value=items }).catch(() => {}); void api<{id:string; title:string}[]>('/mentor/challenges/capabilities').then(items => { if(account.value?.id === owner && challengeOwnerEpoch === epoch) catalog.value=items }).catch(() => {}) } }, { flush: 'sync', immediate: true })
function challengeKey(version: number, requirement: Requirement) { return `${version}:${requirement.sourceText}` }
async function challengeRequirement(version: number, requirement: Requirement) {
  if (!account.value) return
  const owner = account.value.id, epoch = challengeOwnerEpoch, key = challengeKey(version, requirement), explanation = challengeDraft.value[key]?.trim()
  if (!explanation || challengeBusy.value[key]) return
  const requestId = challengeIds.get(key) || crypto.randomUUID()
  challengeIds.set(key, requestId); challengeBusy.value[key] = true
  try {
    await api('/mentor/challenges/job-requirements', 'POST', { accountId: owner, requestId, jobVersion: version, title: requirement.title, sourceText: requirement.sourceText, capabilityId: requirement.capabilityId, explanation })
    if (account.value?.id !== owner || challengeOwnerEpoch !== epoch) return
    challengeStatus.value[key] = requirement.capabilityId ? '已记录，请在学习路线中核实这项质疑。' : '已记录；此岗位要求尚未关联能力，请向 Mentor 说明具体需要核实的内容。'
    challengeIds.delete(key)
    await loadJobChallenges(owner, epoch)
  } catch (e) { if (account.value?.id === owner && challengeOwnerEpoch === epoch) challengeStatus.value[key] = errorMessage(e) }
  finally { if (challengeOwnerEpoch === epoch) challengeBusy.value[key] = false }
}
interface Application { jobId: number; favorite: boolean; status: string | null }
interface ResumeVersion { version: number; submittedAt: string }
interface Analysis { percent: number | null; reason: string | null; findings: { requirement: string; status: string; evidenceIds: number[]; resumeQuote: string }[] }
interface Options { pointsPerAnalysis: number; dailyLimit: number; globalDailyLimit: number }
const analysisOptions = ref<Options | null>(null)
const analyses = ref<Record<number, Analysis>>({})
const analyzing = ref<number | null>(null)
const analysisResultEpoch = new Map<number, number>()
let scanning = false
let alive = true
const attempted = new Map<string, number>()
const failedAnalyses = ref<Record<number, string>>({})
const applications = ref<Application[]>([])
const closedJobs = ref<Job[]>([])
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
  if (!account.value || !alive) return
  const owner=account.value.id, epoch=challengeOwnerEpoch
  const currentOwner = () => alive && epoch === challengeOwnerEpoch ? account.value?.id : undefined
  scanning = true
  try {
    await scanForOwner(entries.value, owner, currentOwner, async entry => {
      if (entry.match.status === 'DIAGNOSIS_REQUIRED' || entry.personalAnalysis) return
      const key = snapshotKey(entry)
      if ((attempted.get(key) ?? 0) > Date.now() - 30 * 1000) return
      attempted.set(key, Date.now())
      analyzing.value = entry.job.id
      delete failedAnalyses.value[entry.job.id]
      try {
        const result = await api<Analysis>(`/jobs/personal-analysis/${entry.match.jobVersion}`, 'POST', { accountId: owner })
        if (currentOwner() !== owner) return
        const current = entries.value.find(item => item.job.id === entry.job.id)
        if (current && snapshotKey(current) === key) { analysisResultEpoch.set(entry.job.id, (analysisResultEpoch.get(entry.job.id) ?? 0) + 1); analyses.value[entry.job.id] = result; delete failedAnalyses.value[entry.job.id] }
      } catch (e) {
        if (currentOwner() !== owner) return
        const current = entries.value.find(item => item.job.id === entry.job.id)
        if (current && snapshotKey(current) === key) failedAnalyses.value[entry.job.id] = errorMessage(e)
      }
    })
  } finally { if (currentOwner() === owner) analyzing.value = null; scanning = false }
}
function retryAnalysis(entry: Entry) {
  attempted.delete(snapshotKey(entry))
  delete failedAnalyses.value[entry.job.id]
  void scan()
}
async function favorite(jobId: number) {
  const token = jobLoadGuard.beginMutation()
  try { await api(`/applications/${jobId}/favorite`, 'PUT', { enabled: !applications.value.find(a => a.jobId === jobId)?.favorite }) }
  catch (e) { if (jobLoadGuard.mutationCurrent(token)) message.value = errorMessage(e) }
  finally { if (jobLoadGuard.finishMutation(token)) void load() }
}
async function progress(jobId: number, event: Event) {
  await submitProgressSelection(event.target as HTMLSelectElement, applications.value.find(a => a.jobId === jobId)?.status, async status => {
    const token = jobLoadGuard.beginMutation()
    try { await api(`/applications/${jobId}/progress`, 'PUT', { status, requestId: crypto.randomUUID() }) }
    catch (e) { if (jobLoadGuard.mutationCurrent(token)) message.value = errorMessage(e) }
    finally { if (jobLoadGuard.finishMutation(token)) void load() }
  })
}

const loading = ref(true)
const message = ref('')
let timer: ReturnType<typeof setInterval> | undefined
const jobLoadGuard = createJobLoadGuard(() => account.value?.id)
watch(() => account.value?.id, () => {
  jobLoadGuard.invalidate(); entries.value = []; applications.value = []; closedJobs.value = []; analyses.value = {}; failedAnalyses.value = {}; versions.value = []; attempted.clear(); message.value = ''
  if (account.value) void load()
}, { flush: 'sync' })
async function load() {
  const ticket = jobLoadGuard.begin()
  const analysisEpochAtStart = new Map(analysisResultEpoch)
  if (!ticket.owner) return
  try {
    const [fresh, latestVersions, tracked, closed] = await Promise.all([api<Entry[]>('/jobs/matches'), api<ResumeVersion[]>('/resume/versions'), api<Application[]>('/applications'), api<Job[]>('/applications/closed-jobs')])
    if (!jobLoadGuard.current(ticket)) return
    const oldKeys = new Map(entries.value.map(entry => [entry.job.id, snapshotKey(entry)]))
    versions.value = latestVersions
    for (const item of fresh) if (oldKeys.get(item.job.id) !== snapshotKey(item)) delete failedAnalyses.value[item.job.id]
    analyses.value = mergeCachedAnalyses(analyses.value, oldKeys, fresh, snapshotKey, id => analysisEpochAtStart.get(id) !== analysisResultEpoch.get(id))
    for (const item of fresh) if (item.personalAnalysis) delete failedAnalyses.value[item.job.id]
    entries.value = fresh
    applications.value = tracked
    closedJobs.value = closed
    void scan()
  } catch (e) { if (jobLoadGuard.current(ticket)) message.value = errorMessage(e) } finally { if (jobLoadGuard.current(ticket)) loading.value = false }
}
onMounted(() => { void loadHints(); void api<Options>('/jobs/personal-analysis/options').then(v => { analysisOptions.value = v; void scan() }).catch(() => {}); void load(); timer = setInterval(() => void load(), 15000) })
onUnmounted(() => { alive = false; if (timer) clearInterval(timer) })
</script>
<template>
  <main id="main" tabindex="-1" class="page jobs-page">
    <RouterLink to="/workspace">返回工作台</RouterLink>
    <h1>岗位</h1>
    <p v-if="analysisOptions && analysisOptions.dailyLimit > 0">岗位综合分析自动使用最近提交的简历和当前能力证据；每个新岗位与材料快照最多预留 {{ analysisOptions.pointsPerAnalysis }} 积分；无可核验评分时释放预留，相同快照不重复扣费，每 24 小时个人最多 {{ analysisOptions.dailyLimit }} 次，全站最多 {{ analysisOptions.globalDailyLimit }} 次（失败尝试也计入次数）；达到上限后将在额度恢复后继续。</p>
    <label>选择简历版本 <select v-model="selectedVersion"><option :value="undefined">请选择</option><option v-for="v in versions" :key="v.version" :value="v.version">版本 {{ v.version }}</option></select></label>
    <RouterLink v-if="selectedVersion" :to="{ name: 'resume-final', query: { version: selectedVersion } }">查看或导出所选简历</RouterLink>
    <p v-if="message" role="alert">{{ message }}</p>
    <p v-if="challengeLoadError" role="alert">{{ challengeLoadError }} <button type="button" @click="account && loadJobChallenges(account.id, challengeOwnerEpoch)">重试加载核验结果</button></p>
    <p v-if="loading">正在加载岗位…</p>
    <p v-else-if="!entries.length && !message">暂无已收录岗位。</p>
    <article v-for="{ job, match } in sortedEntries" :key="job.id">
      <section v-if="jobReassessments(jobChallenges, match.jobVersion).length" aria-label="岗位判断的后续核验">
        <h3>岗位判断的后续核验</h3>
        <p v-for="revision in orderedReassessments(jobReassessments(jobChallenges, match.jobVersion), allChallenges)" :key="revision.id">{{ revision.latest ? '最新核验' : '历史核验' }} · {{ reassessmentTime(revision.reassessedAt) }} · 原要求「{{ revision.requirementText }}」：{{ reassessmentLabel(revision.reassessmentRelation!, revision.verificationOutcome) }} 依据核验题「{{ revision.verificationQuestion }}」及反馈「{{ revision.verificationFeedback }}」。</p>
      </section>
      <h2>{{ job.title }}</h2>
      <p>来源：{{ job.sourceId }} · {{ jobFreshnessLabel(job.verifiedAt, job.needsVerification) }}</p>
      <p>岗位可能随时变动，请打开来源确认是否仍可投递。</p>
      <p v-if="match.status === 'DIAGNOSIS_REQUIRED'">完成首次诊断后查看能力证据覆盖率。</p>
      <p v-else-if="match.result.percent !== null">AI 估算的能力证据覆盖率：{{ match.result.percent }}% · 岗位版本 {{ match.jobVersion }}</p>
      <template v-else-if="!analysisOptions?.dailyLimit || analyses[job.id]?.percent == null">
        <p v-if="match.status === 'ESTIMATE'">岗位要求与能力证据的关联尚待核验，无法计算覆盖率。</p>
        <p v-else-if="match.status === 'UNVERIFIED'">岗位要求尚待核验，暂无法计算匹配度。</p>
        <p v-else-if="match.status === 'FAILED'">岗位要求暂时无法处理。</p>
        <p v-else-if="match.status === 'READY'">暂无足够的岗位能力要求，无法计算匹配度。</p>
        <p v-else-if="match.status === 'PROCESSING'">正在处理岗位要求…</p>
        <p v-else>岗位要求等待核验，暂无法计算匹配度。</p>
      </template>
      <p v-if="match.status === 'ESTIMATE' && match.result.percent !== null">该比例基于 AI 提取和映射的能力要求，可能遗漏或误判，仅供参考，不代表综合岗位匹配。地点、毕业届别、到岗时间及实习时长未计入。</p>
      <p v-else-if="match.status === 'ESTIMATE'">以下要求和证据关联由 AI 提取，可能遗漏或误判，尚待核验。地点、毕业届别、到岗时间和实习时长请以岗位原文为准。</p>
      <details v-if="match.status === 'ESTIMATE'">
        <summary>查看能力证据依据</summary>
        <div v-for="{ requirement: item, label, evidence } in jobEvidenceRows(match.result)" :key="challengeKey(match.jobVersion, item)">
          <p>{{ label }} · {{ item.title }}（岗位原文：{{ item.sourceText }}）<span v-if="evidence"> · 证据：{{ evidence.sourceType }} / {{ evidence.sourceId }}</span></p>
          <form @submit.prevent="challengeRequirement(match.jobVersion, item)">
            <label>质疑这项判断<textarea v-model="challengeDraft[challengeKey(match.jobVersion, item)]" maxlength="4000" required /></label>
            <button type="submit" :disabled="challengeBusy[challengeKey(match.jobVersion, item)]">提交质疑</button>
          </form>
          <p v-if="challengeStatus[challengeKey(match.jobVersion, item)]" role="status">{{ challengeStatus[challengeKey(match.jobVersion, item)] }}</p>
        </div>
      </details>
      <template v-if="analysisOptions && analysisOptions.dailyLimit > 0 && match.status !== 'DIAGNOSIS_REQUIRED'">
        <p v-if="analyzing === job.id">正在分析综合匹配…</p>
        <p v-if="failedAnalyses[job.id]" role="alert">{{ failedAnalyses[job.id] }}</p>
        <button v-if="failedAnalyses[job.id]" type="button" :disabled="analyzing !== null" @click="retryAnalysis({ job, match })">重试分析</button>
        <div v-if="analyses[job.id]">
          <p v-if="analyses[job.id].percent !== null">AI 识别要求的证据覆盖率估算：{{ analyses[job.id].percent }}%。按 AI 提取的要求中有通过证据支持的比例计算；自述和待验证项不算通过。提取或映射可能遗漏或误判，请对照原文判断。</p><p v-else>{{ analyses[job.id].reason || '要求覆盖或证据不足，无法计算覆盖率；请查看待验证项。' }}</p>
          <p v-for="finding in analyses[job.id].findings" :key="finding.requirement">{{ finding.requirement }} · {{ ({ SUPPORTED: 'AI 关联通过证据，关联待核验', SELF_REPORTED: '简历自述，待验证', PENDING: '待验证', MISSING: '暂无依据' } as Record<string,string>)[finding.status] }}<span v-if="finding.evidenceIds.length"> · {{ finding.status === 'SUPPORTED' ? '通过证据' : '尚需练习的核验证据' }} <a v-for="id in finding.evidenceIds" :key="id" :href="`/api/jobs/personal-analysis/evidence/${id}`" target="_blank" rel="noopener noreferrer">{{ id }} </a></span><span v-if="finding.resumeQuote"> · 简历原文：{{ finding.resumeQuote }}</span></p>
        </div>
      </template>
      <p>来源地点：{{ sourceDetails(job.sourceId, job.requirements).locations }}</p>
      <p>来源薪酬字段：{{ sourceDetails(job.sourceId, job.requirements).compensation }}</p>
      <p>岗位可能包含中国以外的地点；请在来源页面核对地点和薪酬。</p>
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
      <RouterLink :to="{name:'interview-setup',query:{jobVersion:match.jobVersion}}">针对这个岗位准备模拟面试</RouterLink>
      <a :href="job.sourceUrl" target="_blank" rel="noopener noreferrer">查看来源并投递</a>
    </article>
    <section v-if="closedJobs.length" class="surface"><h2>已关闭岗位的投递记录</h2><p>这些岗位已不再招聘，你仍可以更新已记录的投递进度。</p>
      <article v-for="job in closedJobs" :key="job.id"><h3>{{ job.title }}</h3>
        <label>投递进度 <select :value="applications.find(a => a.jobId === job.id)?.status ?? ''" @change="progress(job.id, $event)"><option value="">未记录</option><option v-for="(label, value) in statuses" :key="value" :value="value">{{ label }}</option></select></label>
      </article>
    </section>
    <section class="surface"><h2>我的质疑与核验</h2><p>岗位下架或更新后，原判断仍保留在这里。</p>
      <details v-if="diagnoses.length"><summary>质疑诊断报告</summary>
        <form @submit.prevent="submitDiagnosisChallenge">
          <label>诊断报告<select v-model="diagnosisSession" @change="diagnosisExcerpt=''" required><option value="">请选择</option><option v-for="d in diagnoses" :key="d.sessionId" :value="d.sessionId">{{ d.directionId }} · {{ d.sessionId }}</option></select></label>
          <div v-for="d in diagnoses.filter(d => d.sessionId === diagnosisSession)" :key="d.sessionId"><p>{{ d.summary }}</p><p v-for="f in d.findings" :key="f.capabilityId">{{ f.highlight }}</p>
            <p v-for="revision in orderedReassessments(diagnosisReassessments(jobChallenges, d.sessionId), allChallenges)" :key="revision.id">{{ revision.latest ? '最新核验' : '历史核验' }} · {{ reassessmentTime(revision.reassessedAt) }} · 原报告「{{ revision.reportExcerpt }}」：{{ reassessmentLabel(revision.reassessmentRelation!, revision.verificationOutcome) }} 依据核验题「{{ revision.verificationQuestion }}」及反馈「{{ revision.verificationFeedback }}」。</p>
          </div>
          <label>复制需要核对的报告原文（最多 1000 字）<textarea v-model="diagnosisExcerpt" required maxlength="1000" /></label>
          <label>你的说明<textarea v-model="diagnosisReason" required maxlength="4000" /></label><button type="submit">提交质疑</button>
        </form><p v-if="diagnosisMessage" role="status">{{ diagnosisMessage }}</p>
      </details>
        <div v-for="c in jobChallenges" :key="c.id">
          <p>{{ c.parentChallengeId ? '后续核验 · ' : '' }}质疑「{{ c.requirementTitle || c.reportExcerpt }}」：{{ c.explanation }} · {{ c.status === 'PENDING' ? '待核实' : c.status === 'CAPABILITY_VERIFIED' ? (c.reassessmentRelation ? '已重新评估' : (c.assessmentId || c.diagnosisSessionId) ? '能力已核验，报告判断仍待核实' : '能力已核验，岗位关联仍待核实') : '已核实' }}</p>
          <p v-if="c.verificationOutcome">{{ c.capabilityId }} 核验结果：{{ c.verificationOutcome === 'PASSED' ? '通过' : '需要继续练习' }}。{{ c.verificationFeedback }} <a v-if="c.verificationEvidenceId" :href="`/api/jobs/personal-analysis/evidence/${c.verificationEvidenceId}`" target="_blank" rel="noopener noreferrer">查看证据</a></p>
          <p v-if="c.reassessmentRelation">{{ reassessmentLabel(c.reassessmentRelation, c.verificationOutcome) }} 依据核验题「{{ c.verificationQuestion }}」及反馈「{{ c.verificationFeedback }}」。</p>
          <button v-if="c.status === 'CAPABILITY_VERIFIED' && !c.reassessmentRelation" type="button" :disabled="challengeBusy[String(c.id)]" @click="reassessChallenge(c)">重新评估原判断与核验证据（按 AI 费率消耗积分）</button>
          <p v-if="c.reassessmentRelation || (c.status === 'PENDING' && c.capabilityId)">生成核验题和提交回答后的 AI 评分分别按 AI 费率消耗积分。</p>
          <button v-if="c.reassessmentRelation" type="button" :disabled="challengeBusy[String(c.id)]" @click="followupChallenge(c)">使用新题继续核验（保留本次结果）</button>
          <p v-if="challengeStatus[`revision:${c.id}`]" role="alert">{{ challengeStatus[`revision:${c.id}`] }}</p>
          <button v-if="c.status === 'PENDING' && c.capabilityId" type="button" :disabled="challengeBusy[String(c.id)]" @click="verifyChallenge(c)">核实这项质疑</button>
          <div v-if="c.status === 'PENDING' && !c.originalRequirementCapabilityId && !c.verificationId">
            <p>选择你想核验的现有能力，开始核验前可以更改；该选择不会自动确认原判断。</p>
            <label>核验能力<select v-model="chosenCapabilities[c.id]"><option value="">请选择</option><option v-for="cap in catalog" :key="cap.id" :value="cap.id">{{ cap.title }}</option></select></label>
            <button type="button" :disabled="!chosenCapabilities[c.id] || challengeBusy[String(c.id)]" @click="selectChallengeCapability(c)">确认核验能力</button>
            <p v-if="challengeStatus[`choice:${c.id}`]" role="alert">{{ challengeStatus[`choice:${c.id}`] }}</p>
          </div>
          <p v-if="c.capabilityId && !c.originalRequirementCapabilityId && !c.reassessmentRelation">你选择的能力可单独核验；{{ (c.assessmentId || c.diagnosisSessionId) ? '原报告判断仍待核实。' : '岗位要求与该能力的关联仍待核实，匹配结果不会因此自动关联。' }}</p>
          <div v-if="verification?.challengeId === c.id">
            <p>{{ verification.question }}</p>
            <form v-if="c.status === 'PENDING'" @submit.prevent="answerChallenge"><label>你的回答<textarea v-model="verificationAnswer" required maxlength="10000" /></label><button type="submit" :disabled="challengeBusy[String(c.id)]">提交核验</button></form>
            <p v-if="verificationResult" role="status">{{ verificationResult }}</p>
          </div>
        </div>
        <p v-if="verificationResult && !verification" role="alert">{{ verificationResult }}</p>
    </section>
  </main>
</template>

<style scoped>
.jobs-page > article {
  margin-block: 1rem;
  padding: 1rem;
  border: 1px solid var(--outline);
  border-radius: .75rem;
  overflow-wrap: anywhere;
}
.jobs-page fieldset { min-inline-size: 0; }
</style>
