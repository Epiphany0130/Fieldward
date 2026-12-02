<script setup lang="ts">
import { challengeLabel, reassessmentLabel } from '../challengeDisplay.mjs'
import { computed, reactive, ref, watch } from 'vue'
import { createOwnerLoader } from '../learningOwnerLoader.mjs'
import { finishVerification } from '../learningVerificationRequest.mjs'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { api, errorMessage } from '../api'
import { account } from '../session'
import type { SideChat } from '../mentor'
import { readDirectionRoute, type RouteSnapshot } from '../directionRoute'

interface Challenge { parentChallengeId: number | null; verificationQuestion: string | null; reassessmentRelation: string | null; requirementText: string | null; assessmentId: number | null; diagnosisSessionId: string | null; reportExcerpt: string | null; verificationOutcome: string | null; verificationFeedback: string | null; id: number; originalEvidenceId: number | null; capabilityId: string; explanation: string; status: string; verificationEvidenceId: number | null; jobVersionId: number | null; requirementTitle: string | null }
const route = useRoute()
const router = useRouter()
const loaded = reactive<{ owner: string | undefined; snapshot: RouteSnapshot | undefined; challenges: Challenge[]; error: unknown }>({ owner: undefined, snapshot: undefined, challenges: [], error: '' })
const snapshot = computed({ get: () => loaded.snapshot, set: value => { loaded.snapshot = value } })
const error = computed({ get: () => typeof loaded.error === 'string' ? loaded.error : errorMessage(loaded.error), set: value => { loaded.error = value } })
const busy = ref(false)
const verifying = ref('')
const question = ref<{ id: number; question: string }>()
const answer = ref('')
const verificationRequest = ref<{ key: string; id: string }>()
const result = ref<{ evidenceId: number; outcome: string; feedback: string }>()
const challenges = computed({ get: () => loaded.challenges, set: value => { loaded.challenges = value } })
const explanations = ref<Record<number, string>>({})
const challengeRequests = new Map<number, string>()
let ownerEpoch = 0
async function readRoute(owner: string, direction: string): Promise<[RouteSnapshot, Challenge[]]> {
  return Promise.all([readDirectionRoute(owner, direction), api<Challenge[]>('/mentor/challenges')])
}
const loadOwner = createOwnerLoader(loaded, readRoute)

watch(() => [account.value?.id, String(route.params.directionId)] as const, ([owner, direction]) => { ownerEpoch++; busy.value = false; verifying.value = ''; question.value = undefined; verificationRequest.value = undefined; result.value = undefined; answer.value = ''; explanations.value = {}; challengeRequests.clear(); void loadOwner(owner, direction) }, { immediate: true, flush: 'sync' })
function requestKey(owner: string, capability: string) { return `learning-verification:${owner}:${capability}` }
async function startVerification(capability: string, challengeId?: number) {
  if (!account.value || busy.value) return
  const owner = account.value.id
  const epoch = ownerEpoch
  busy.value = true; error.value = ''; verifying.value = capability; question.value = undefined; verificationRequest.value = undefined; result.value = undefined; answer.value = ''
  const key = requestKey(owner, capability) + (challengeId ? `:challenge:${challengeId}` : '')
  const requestId = sessionStorage.getItem(key) || crypto.randomUUID()
  sessionStorage.setItem(key, requestId)
  try {
    await api<SideChat>(`/learning/topics/${encodeURIComponent(capability)}`, 'POST', { accountId: owner })
    if (account.value?.id !== owner || ownerEpoch !== epoch) return
    const value = await api<{ id: number; question: string }>(`/learning/topics/${encodeURIComponent(capability)}/verifications`, 'POST', { accountId: owner, requestId, challengeId })
    if (account.value?.id === owner && ownerEpoch === epoch) { question.value = value; verificationRequest.value = { key, id: requestId } }
  } catch (e) { if (account.value?.id === owner && ownerEpoch === epoch) error.value = errorMessage(e) }
  finally { if (ownerEpoch === epoch) busy.value = false }
}
async function submitVerification() {
  if (!account.value || !question.value || !verificationRequest.value || busy.value || !answer.value.trim()) return
  const owner = account.value.id
  const epoch = ownerEpoch
  busy.value = true; error.value = ''
  try {
    const request = verificationRequest.value
    const value = await finishVerification(sessionStorage, request.key, request.id, () => api<{ evidenceId: number; outcome: string; feedback: string }>(`/learning/verifications/${question.value!.id}/answer`, 'POST', { accountId: owner, answer: answer.value }))
    if (account.value?.id === owner && ownerEpoch === epoch) {
      result.value = value
      await refresh(owner, epoch)
    }
  } catch (e) { if (account.value?.id === owner && ownerEpoch === epoch) error.value = errorMessage(e) }
  finally { if (ownerEpoch === epoch) busy.value = false }
}
function newVerification() {
  if (account.value) {
    const prefix = requestKey(account.value.id, verifying.value)
    sessionStorage.removeItem(prefix)
  }
  const capability = verifying.value
  verifying.value = ''; question.value = undefined; result.value = undefined
  void startVerification(capability)
}
async function refresh(owner: string, epoch: number) {
  const [next, items] = await readRoute(owner, String(route.params.directionId))
  if (account.value?.id === owner && ownerEpoch === epoch) { snapshot.value = next; challenges.value = items }
}
async function reassessChallenge(id: number) {
  if (!account.value || busy.value) return
  const owner = account.value.id, epoch = ownerEpoch
  busy.value = true; error.value = ''
  try {
    await api(`/mentor/challenges/${id}/reassessment`, 'POST', { accountId: owner })
    if (account.value?.id === owner && epoch === ownerEpoch) await refresh(owner, epoch)
  } catch (e) { if (account.value?.id === owner && epoch === ownerEpoch) error.value = errorMessage(e) }
  finally { if (ownerEpoch === epoch) busy.value = false }
}
async function followupChallenge(c: Challenge) {
  if (!account.value || busy.value) return
  const owner=account.value.id, epoch=ownerEpoch, key=`challenge-followup:${owner}:${c.id}`
  const requestId=sessionStorage.getItem(key) || crypto.randomUUID()
  sessionStorage.setItem(key,requestId); busy.value=true; error.value=''
  let child: Challenge | undefined
  try {
    child=await api<Challenge>(`/mentor/challenges/${c.id}/followup`, 'POST', {accountId:owner,requestId})
    if (account.value?.id !== owner || epoch !== ownerEpoch) return
    sessionStorage.removeItem(key); await refresh(owner,epoch)
  } catch (e) { if (account.value?.id === owner && epoch === ownerEpoch) error.value=errorMessage(e) }
  finally { if (ownerEpoch === epoch) busy.value=false }
  if (child && account.value?.id === owner && epoch === ownerEpoch) await startVerification(child.capabilityId,child.id)
}
async function challenge(evidenceId: number) {
  if (!account.value || busy.value || !explanations.value[evidenceId]?.trim()) return
  const owner = account.value.id
  const epoch = ownerEpoch
  const requestId = challengeRequests.get(evidenceId) || crypto.randomUUID()
  challengeRequests.set(evidenceId, requestId)
  busy.value = true; error.value = ''
  try {
    await api('/mentor/challenges', 'POST', { accountId: owner, requestId, evidenceId, explanation: explanations.value[evidenceId] })
    if (account.value?.id !== owner || ownerEpoch !== epoch) return
    challengeRequests.delete(evidenceId)
    await refresh(owner, epoch)
  } catch (e) { if (account.value?.id === owner && ownerEpoch === epoch) error.value = errorMessage(e) }
  finally { if (ownerEpoch === epoch) busy.value = false }
}
async function open(capabilityId: string) {
  if (!account.value || busy.value) return
  const owner = account.value.id, epoch = ownerEpoch
  busy.value = true; error.value = ''
  try {
    const side = await api<SideChat>(`/learning/topics/${encodeURIComponent(capabilityId)}`, 'POST', { accountId: owner })
    if (account.value?.id === owner && ownerEpoch === epoch) await router.push({ name: 'workspace', query: { side: side.id } })
  } catch (e) { if (account.value?.id === owner && ownerEpoch === epoch) error.value = errorMessage(e) }
  finally { if (ownerEpoch === epoch) busy.value = false }
}
</script>

<template>
  <main id="main" tabindex="-1" class="page learning-route">
    <RouterLink :to="{ name: 'workspace' }">返回工作台</RouterLink>
    <h1>{{ snapshot ? (snapshot.diagnosis ? '个人学习路线' : '方向基础课程') : '方向课程' }}</h1>
    <RouterLink v-if="snapshot?.diagnosis" :to="{name:'direction-diagnosis-report',params:{directionId:snapshot.directionId}}">查看最近一次诊断报告</RouterLink>
    <template v-if="snapshot">
      <p>{{ snapshot.directionTitle }}</p>
      <h2>{{ snapshot.diagnosis ? '诊断后的推荐顺序' : '基础课程目录' }}</h2>
      <p>{{ snapshot.diagnosis ? '推荐顺序会结合最新核验结果调整。' : '完成当前求职方向的诊断后，可在这里查看个人学习路线。' }}你可以自由选择知识点进入文字旁聊。</p>
    </template>
    <p v-if="error" class="notice notice-error" role="alert">{{ error }}</p>
    <p v-if="!snapshot && !error" role="status">正在读取方向课程…</p>
    <ol v-if="snapshot" class="topics">
      <li v-for="item in snapshot.capabilities" :key="item.capabilityId" class="surface topic">
        <h2>{{ item.title }}</h2>
        <p>{{ item.objective }}</p>
        <p v-if="item.currentOutcome === 'PASSED'">最近核验已通过，可以复习巩固。</p>
        <p v-else-if="item.currentOutcome === 'NEEDS_PRACTICE'">最近核验建议继续练习。</p>
        <p v-else>尚待核验，可按需学习。</p>
        <details v-if="item.evidence.some(e => ['DIAGNOSIS','LEARNING','INTERVIEW','LEGACY_VERIFICATION','LEGACY_ASSESSMENT','SELF_REPORT'].includes(e.sourceType))">
          <summary>质疑已有判断</summary>
          <div v-for="evidence in item.evidence.filter(e => ['DIAGNOSIS','LEARNING','INTERVIEW','LEGACY_VERIFICATION','LEGACY_ASSESSMENT','SELF_REPORT'].includes(e.sourceType))" :key="evidence.id">
            <p>{{ evidence.sourceType }} · {{ evidence.outcome }} · 记录 {{ evidence.id }}</p>
            <div v-for="c in challenges.filter(c => c.originalEvidenceId === evidence.id)" :key="c.id"><p>{{ c.explanation }} — {{ c.status === 'PENDING' ? '等待进一步核验' : '已完成核验，岗位匹配会使用最新证据' }}</p><button v-if="c.status === 'PENDING'" class="button" type="button" :disabled="busy" @click="startVerification(item.capabilityId, c.id)">核实这项质疑</button></div>
            <form @submit.prevent="challenge(evidence.id)">
              <label>告诉 Mentor 哪一点不准确<textarea v-model="explanations[evidence.id]" required maxlength="4000" rows="2" /></label>
              <button class="button" :disabled="busy || !explanations[evidence.id]?.trim()">提交质疑</button>
            </form>
          </div>
          <p>提交后请使用下方独立核验；完成核验前原有判断保持不变。</p>
        </details>
        <div v-for="c in challenges.filter(c => c.originalEvidenceId === null && c.capabilityId === item.capabilityId)" :key="c.id">
          <p>{{ challengeLabel(c) }}：{{ c.explanation }} — {{ c.status === 'PENDING' ? '等待核验' : c.status === 'CAPABILITY_VERIFIED' ? (c.reassessmentRelation ? '已重新评估' : c.jobVersionId ? '能力已核验，岗位关联仍待核实' : '能力已核验，报告判断仍待核实') : '已完成核验' }}</p>
          <p v-if="c.verificationOutcome">核验结果：{{ c.verificationOutcome === 'PASSED' ? '通过' : '需要继续练习' }}。{{ c.verificationFeedback }}</p>
          <p v-if="c.reassessmentRelation">{{ reassessmentLabel(c.reassessmentRelation, c.verificationOutcome) }} 依据核验题「{{ c.verificationQuestion }}」及反馈「{{ c.verificationFeedback }}」。</p>
          <button v-if="c.status === 'CAPABILITY_VERIFIED' && !c.reassessmentRelation" class="button" type="button" :disabled="busy" @click="reassessChallenge(c.id)">重新评估原判断与核验证据（按 AI 费率消耗积分）</button>
          <p v-if="c.reassessmentRelation || c.status === 'PENDING'">生成核验题和提交回答后的 AI 评分分别按 AI 费率消耗积分。</p>
          <button v-if="c.reassessmentRelation" class="button" type="button" :disabled="busy" @click="followupChallenge(c)">使用新题继续核验（保留本次结果）</button>
          <button v-if="c.status === 'PENDING'" class="button" type="button" :disabled="busy" @click="startVerification(item.capabilityId, c.id)">核实这项质疑</button>
        </div>
        <button class="button button-primary" type="button" :disabled="busy" @click="open(item.capabilityId)">学习这个知识点</button>
        <p>生成核验题和提交回答后的 AI 评分分别按 AI 费率消耗积分。</p>
        <button class="button" type="button" :disabled="busy" @click="startVerification(item.capabilityId)">独立核验</button>
        <section v-if="verifying === item.capabilityId" aria-label="独立核验">
          <p v-if="busy" role="status">正在处理，请稍候…</p>
          <template v-if="question">
            <p>{{ question.question }}</p>
            <form v-if="!result" @submit.prevent="submitVerification">
              <label>你的回答<textarea v-model="answer" required maxlength="10000" rows="5" /></label>
              <button class="button" type="submit" :disabled="busy || !answer.trim()">提交核验</button>
            </form>
            <div v-else role="status">
              <p>{{ result.outcome === 'PASSED' ? '核验通过' : '建议继续练习' }}</p>
              <p>{{ result.feedback }}</p>
              <button class="button" type="button" :disabled="busy" @click="newVerification">再做一道</button>
            </div>
          </template>
        </section>
      </li>
    </ol>
  </main>
</template>

<style scoped>
.learning-route { width: min(100% - 2rem, 65rem); }
.topics { display: grid; gap: 1rem; padding-left: 1.5rem; }
.topic { padding: 1rem; }
.topic textarea { display: block; width: 100%; margin: .5rem 0; }
.topic h2 { font-size: 1.15rem; }
.topic p { color: var(--muted); line-height: 1.6; }
</style>
