<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { createOwnerLoader } from '../learningOwnerLoader.mjs'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { api, errorMessage } from '../api'
import { account } from '../session'
import type { SideChat } from '../mentor'

interface Evidence { id: number; outcome: string; sourceType: string }
interface Challenge { id: number; originalEvidenceId: number | null; capabilityId: string; explanation: string; status: string; verificationEvidenceId: number | null; jobVersionId: number | null; requirementTitle: string | null }
interface Capability { capabilityId: string; title: string; objective: string; evidence: Evidence[] }
interface RouteSnapshot { capabilities: Capability[] }
const route = useRoute()
const router = useRouter()
const loaded = reactive<{ owner: string | undefined; snapshot: RouteSnapshot | undefined; challenges: Challenge[]; error: unknown }>({ owner: undefined, snapshot: undefined, challenges: [], error: '' })
const snapshot = computed({ get: () => loaded.snapshot, set: value => { loaded.snapshot = value } })
const error = computed({ get: () => typeof loaded.error === 'string' ? loaded.error : errorMessage(loaded.error), set: value => { loaded.error = value } })
const busy = ref(false)
const verifying = ref('')
const question = ref<{ id: number; question: string }>()
const answer = ref('')
const result = ref<{ evidenceId: number; outcome: string; feedback: string }>()
const challenges = computed({ get: () => loaded.challenges, set: value => { loaded.challenges = value } })
const explanations = ref<Record<number, string>>({})
const challengeRequests = new Map<number, string>()
let ownerEpoch = 0
const loadOwner = createOwnerLoader(loaded, async () => Promise.all([api<RouteSnapshot>(`/career/directions/${encodeURIComponent(String(route.params.directionId))}/route`), api<Challenge[]>('/mentor/challenges')]))
watch(() => account.value?.id, owner => { ownerEpoch++; busy.value = false; verifying.value = ''; question.value = undefined; result.value = undefined; answer.value = ''; explanations.value = {}; challengeRequests.clear(); void loadOwner(owner) }, { immediate: true, flush: 'sync' })
function requestKey(owner: string, capability: string) { return `learning-verification:${owner}:${capability}` }
async function startVerification(capability: string, challengeId?: number) {
  if (!account.value || busy.value) return
  const owner = account.value.id
  const epoch = ownerEpoch
  busy.value = true; error.value = ''; verifying.value = capability; question.value = undefined; result.value = undefined; answer.value = ''
  const key = requestKey(owner, capability) + (challengeId ? `:challenge:${challengeId}` : '')
  const requestId = sessionStorage.getItem(key) || crypto.randomUUID()
  sessionStorage.setItem(key, requestId)
  try {
    await api<SideChat>(`/learning/topics/${encodeURIComponent(capability)}`, 'POST', { accountId: owner })
    if (account.value?.id !== owner || ownerEpoch !== epoch) return
    const value = await api<{ id: number; question: string }>(`/learning/topics/${encodeURIComponent(capability)}/verifications`, 'POST', { accountId: owner, requestId, challengeId })
    if (account.value?.id === owner && ownerEpoch === epoch) question.value = value
  } catch (e) { if (account.value?.id === owner && ownerEpoch === epoch) error.value = errorMessage(e) }
  finally { if (ownerEpoch === epoch) busy.value = false }
}
async function submitVerification() {
  if (!account.value || !question.value || busy.value || !answer.value.trim()) return
  const owner = account.value.id
  const epoch = ownerEpoch
  busy.value = true; error.value = ''
  try {
    const value = await api<{ evidenceId: number; outcome: string; feedback: string }>(`/learning/verifications/${question.value.id}/answer`, 'POST', { accountId: owner, answer: answer.value })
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
  const [next, items] = await Promise.all([api<RouteSnapshot>(`/career/directions/${encodeURIComponent(String(route.params.directionId))}/route`), api<Challenge[]>('/mentor/challenges')])
  if (account.value?.id === owner && ownerEpoch === epoch) { snapshot.value = next; challenges.value = items }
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
    <h1>学习路线</h1>
    <p>可以按照推荐顺序学习，也可以选择任何感兴趣的知识点。选择后进入文字旁聊。</p>
    <p v-if="error" class="notice notice-error" role="alert">{{ error }}</p>
    <p v-if="!snapshot && !error" role="status">正在读取学习路线…</p>
    <ol v-if="snapshot" class="topics">
      <li v-for="item in snapshot.capabilities" :key="item.capabilityId" class="surface topic">
        <h2>{{ item.title }}</h2>
        <p>{{ item.objective }}</p>
        <p v-if="item.evidence.some(e => e.outcome === 'PASSED')">已有通过记录，可以复习巩固。</p>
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
          <p>岗位要求「{{ c.requirementTitle }}」：{{ c.explanation }} — {{ c.status === 'PENDING' ? '等待核验' : c.status === 'CAPABILITY_VERIFIED' ? '能力已核验，岗位关联仍待核实' : '已完成核验' }}</p>
          <button v-if="c.status === 'PENDING'" class="button" type="button" :disabled="busy" @click="startVerification(item.capabilityId, c.id)">核实这项岗位质疑</button>
        </div>
        <button class="button button-primary" type="button" :disabled="busy" @click="open(item.capabilityId)">学习这个知识点</button>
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
