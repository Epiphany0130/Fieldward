<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { ApiError, api, errorMessage } from '../api'
import { account, forgetSession } from '../session'
import MentorChat from '../components/MentorChat.vue'
import LocalLearningCall from '../components/LocalLearningCall.vue'
import { localDiagnosisPort } from '../localDiagnosis.mjs'
import type { SideChat } from '../mentor'
import type { CareerAssessment } from '../career'
import { createWorkspaceOwnerGuard } from '../workspaceOwnerGuard.mjs'

interface Workspace {
  conversationId: string
  createdAt: string
  latestResumeVersion: number | null
  resumeName: string | null
  careerOnboardingRequired: boolean
}

const learningPort = import.meta.env.DEV
  ? localDiagnosisPort(true, window.location.protocol, window.location.hostname, import.meta.env.VITE_FIELDWARD_LEARNING_PORT)
  : undefined
const chat = ref<InstanceType<typeof MentorChat>>()
const router = useRouter()
const route = useRoute()
const workspace = ref<Workspace>()
const career = ref<CareerAssessment | null>(null)
const nextStep = ref('')
const historyEpoch = ref(0)
const forgetNotice = ref('')
function refreshAfterForget(notice: string) {
  forgetNotice.value = notice
  historyEpoch.value++
  void loadWorkspace()
}
const report = computed(() => career.value?.report)
const interviewReady = computed(() => report.value?.stage === 'INTERVIEW_READY')
const loading = ref(true)
const message = ref('')
const sides = ref<SideChat[]>([])
const sideTitle = ref('')
const sideError = ref('')
const creatingSide = ref(false)
const selectedSide = computed(() => sides.value.find(side => side.id === route.query.side && !side.verificationId))
const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'long' })
const ownerGuard = createWorkspaceOwnerGuard(() => account.value?.id)
const chatExpired = shallowRef<() => void>(() => {})

async function expireSession() {
  forgetSession()
  await router.replace({ name: 'login' })
}

async function loadWorkspace() {
  const token = ownerGuard.beginLoad()
  if (!token.owner) return
  loading.value = true
  message.value = ''
  try {
    const state = await api<{ accountId: string; workspace: Workspace | null; career: CareerAssessment | null; nextStep: string | null }>('/workspace')
    if (!ownerGuard.current(token)) return
    if (state.accountId !== account.value?.id) throw new ApiError(403, '登录账号已变更，请刷新页面。')
    if (!state.workspace) {
      await router.replace({ name: 'resume-draft' })
      return
    }
    if (state.workspace.latestResumeVersion !== null && state.workspace.careerOnboardingRequired && state.career?.status !== 'READY') {
      await router.replace({ name: 'career-direction' })
      return
    }
    const channels = await api<{ accountId: string; sides: SideChat[] }>('/mentor/side-chats')
    if (!ownerGuard.current(token)) return
    if (channels.accountId !== account.value?.id) throw new ApiError(403, '登录账号已变更，请刷新页面。')
    workspace.value = state.workspace
    career.value = state.career
    nextStep.value = state.nextStep ?? ''
    sides.value = channels.sides
  } catch (error) {
    if (!ownerGuard.current(token)) return
    if (error instanceof ApiError && error.status === 401) {
      await expireSession()
    } else {
      message.value = errorMessage(error)
    }
  } finally {
    if (ownerGuard.current(token)) loading.value = false
  }
}

async function createSide() {
  if (!account.value || creatingSide.value || !sideTitle.value.trim()) return
  const token = ownerGuard.begin()
  creatingSide.value = true
  sideError.value = ''
  try {
    const result = await api<SideChat>('/mentor/side-chats', 'POST', { accountId: token.owner, title: sideTitle.value.trim() })
    if (!ownerGuard.current(token)) return
    if (!sides.value.some(({ id }) => id === result.id)) sides.value.unshift(result)
    sideTitle.value = ''
    await router.push({ name: 'workspace', query: { side: result.id } })
  } catch (error) {
    if (ownerGuard.current(token) && error instanceof ApiError && error.status === 401) await expireSession()
    else if (ownerGuard.current(token)) sideError.value = errorMessage(error)
  } finally {
    if (ownerGuard.current(token)) creatingSide.value = false
  }
}

watch(() => account.value?.id, () => {
  ownerGuard.invalidate()
  chatExpired.value = ownerGuard.guardChild(() => { void expireSession() })
  workspace.value = undefined
  career.value = null
  nextStep.value = ''
  sides.value = []
  sideTitle.value = ''
  sideError.value = ''
  creatingSide.value = false
  message.value = ''
  loading.value = true
  void loadWorkspace()
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => ownerGuard.invalidate())
</script>

<template>
  <main id="main" tabindex="-1" class="page workspace-page" :aria-busy="loading">
    <header class="workspace-heading">
      <h1>学生工作台</h1>
      <p v-if="!loading && !message && workspace && nextStep" class="workspace-guidance">
        <strong>Mentor ·</strong> {{ nextStep }}
      </p>
    </header>
    <div class="workspace-layout">
      <div class="workspace-main">
        <p v-if="loading" role="status" class="workspace-feedback">正在打开工作台…</p>
        <div v-else-if="message" class="surface workspace-feedback">
          <p class="notice notice-error" role="alert">{{ message }}</p>
          <button class="button button-quiet" type="button" @click="loadWorkspace">重新加载</button>
        </div>
        <section v-else-if="workspace" class="surface conversation" aria-labelledby="conversation-title">
          <header class="conversation-header">
            <span class="mentor-mark" aria-hidden="true">M</span>
            <div>
              <h2 id="conversation-title">{{ selectedSide ? selectedSide.title : 'Mentor 主对话' }}</h2>
              <p v-if="selectedSide">旁聊 · 与主对话共享记忆</p>
              <p v-else>创建于 <time :datetime="workspace.createdAt">{{ dateFormat.format(new Date(workspace.createdAt)) }}</time></p>
            </div>
          </header>
          <LocalLearningCall v-if="learningPort && account && selectedSide?.capabilityId" :key="account.id+':'+selectedSide.id"
                             :owner="account.id" :side="selectedSide.id" :port="learningPort" @saved="chat?.reloadHistory()" />
          <p v-if="forgetNotice" class="notice chat-notice" role="status">{{ forgetNotice }}</p>
          <KeepAlive :key="historyEpoch" :max="8">
            <MentorChat v-if="account" ref="chat" :key="`${workspace.conversationId}:${selectedSide?.id ?? 'main'}`"
                        :topic-title="!learningPort && selectedSide?.capabilityId ? selectedSide.title : undefined"
                        :account-id="account.id" :side-id="selectedSide?.id ?? null" @expired="chatExpired" @direction-changed="loadWorkspace" @refresh-after-forget="refreshAfterForget" />
          </KeepAlive>
        </section>
        <nav class="workspace-links workspace-shortcuts" aria-label="工作台快捷入口">
          <RouterLink :to="{ name: 'diagnosis' }">开始方向诊断</RouterLink>
          <RouterLink to="/workspace/credits">我的积分</RouterLink>
          <RouterLink :to="{ name: 'interview-reports' }">我的面经</RouterLink>
          <RouterLink :to="{ name: 'interview-setup' }">准备模拟面试</RouterLink>
          <RouterLink v-if="workspace && !loading && !message" to="/workspace/jobs">浏览岗位</RouterLink>
        </nav>
      </div>

      <aside v-if="!loading && !message && workspace" class="workspace-rail" aria-label="职业方向、简历与对话">
        <section v-if="career && !report" class="surface rail-card direction-card" aria-label="当前方向">
          <div>
            <p class="rail-label">职业方向</p>
            <h2>{{ career.directionTitle }}</h2>
            <p>{{ career.status === 'FAILED' ? '分析未完成，可以重试。' : career.status === 'ANALYZING' ? '正在分析简历。' : '等待继续分析。' }}</p>
          </div>
          <div class="workspace-links">
            <RouterLink class="button button-quiet" :to="{ name: 'career-direction', query: { change: '1' } }">查看方向与分析状态</RouterLink>
            <RouterLink class="button button-quiet" :to="{ name: 'learning-route', params: { directionId: career.directionId } }">方向课程与诊断结果</RouterLink>
          </div>
        </section>
        <section v-if="career && report" class="surface rail-card direction-card" aria-labelledby="fit-heading">
          <div>
            <p class="rail-label">职业方向</p>
            <h2 id="fit-heading">{{ career.directionTitle }}</h2>
            <p v-if="report.matchPercent !== null">简历初评匹配度 <strong>{{ report.matchPercent }}%</strong></p>
            <p v-else>简历初评暂未评分</p>
          </div>
          <div class="fit-next">
            <p>简历初评使用第 {{ career.resumeVersion }} 版简历，方向诊断完成后可查看个人学习路线。</p>
          </div>
          <div class="workspace-links">
            <RouterLink class="button button-primary"
                        :to="{ name: !report.route && interviewReady ? 'career-interview' : 'career-plan', params: { id: career.id } }">
              查看简历初评
            </RouterLink>
            <RouterLink class="button button-quiet" :to="{ name: 'learning-route', params: { directionId: career.directionId } }">方向课程与诊断结果</RouterLink>
            <RouterLink class="button button-quiet" :to="{ name: 'career-direction', query: { change: '1' } }">更换方向或重评</RouterLink>
            <RouterLink v-if="career.needsReanalysis" class="button button-quiet"
                        :to="{ name: 'career-direction', query: { reanalyze: career.directionId } }">使用新版 AI 分析</RouterLink>
          </div>
        </section>
        <section class="surface rail-card workspace-resume" aria-labelledby="workspace-resume-title">
          <div>
            <h2 id="workspace-resume-title">我的简历</h2>
            <p v-if="workspace.latestResumeVersion !== null">已提交第 {{ workspace.latestResumeVersion }} 版</p>
            <p v-else>暂无已提交的简历</p>
            <p v-if="workspace.resumeName" class="workspace-resume-name">{{ workspace.resumeName }}</p>
          </div>
          <div class="workspace-links">
            <RouterLink class="button button-quiet" :to="{ name: 'resume-draft' }">编辑简历</RouterLink>
            <RouterLink class="button button-quiet"
                        :to="{ name: 'resume-upload', query: { from: 'workspace' } }">上传新版本</RouterLink>
            <RouterLink v-if="workspace.latestResumeVersion !== null" class="button button-primary"
                        :to="{ name: 'resume-final', query: { version: String(workspace.latestResumeVersion) } }">查看成稿</RouterLink>
            <RouterLink v-if="!report && workspace.latestResumeVersion !== null" class="button button-quiet"
                        :to="{ name: 'career-direction', query: { change: '1' } }">选择求职方向</RouterLink>
          </div>
        </section>
        <section class="surface rail-card side-chats" aria-labelledby="side-heading">
          <h2 id="side-heading">对话</h2>
          <nav aria-label="切换 Mentor 对话">
            <RouterLink :to="{ name: 'workspace' }" :aria-current="selectedSide ? undefined : 'page'">主对话</RouterLink>
            <RouterLink v-for="side in sides" :key="side.id" :to="side.verificationId ? { name: 'career-skills', params: { id: side.verificationId } } : { name: 'workspace', query: { side: side.id } }"
                        :aria-current="selectedSide?.id === side.id ? 'page' : undefined">
              {{ side.verificationId ? side.title.slice(0, side.title.lastIndexOf(' · ')) : side.title }}
            </RouterLink>
          </nav>
          <form class="side-form" @submit.prevent="createSide">
            <label for="side-title">新建旁聊或通用学习主题</label>
            <input id="side-title" v-model="sideTitle" maxlength="80" placeholder="例如：复盘数据库项目">
            <button class="button button-quiet" :disabled="creatingSide || !sideTitle.trim()" type="submit">创建旁聊</button>
            <p v-if="sideError" class="notice notice-error" role="alert">{{ sideError }}</p>
          </form>
        </section>
      </aside>
    </div>
  </main>
</template>

<style scoped>
.workspace-page {
  --ink: #29262e;
  --muted: #655f6d;
  --primary: #51406e;
  --primary-hover: #393047;
  --outline: #dcd6df;
  --surface: #fffdf9;
  width: min(calc(100% - 3rem), 74rem);
  margin: clamp(1.5rem, 4vw, 3.2rem) auto 3rem;
  color: var(--ink);
}

.workspace-heading { margin-bottom: clamp(1.25rem, 2.6vw, 2rem); }
.workspace-heading h1 { margin: 0; font-size: clamp(2rem, 4.1vw, 3.45rem); line-height: 1.18; }
.workspace-guidance { max-width: 62rem; margin-top: .65rem; line-height: 1.65; overflow-wrap: anywhere; color: var(--muted); }
.workspace-guidance strong { color: var(--primary); }
.workspace-layout { display: grid; grid-template-columns: minmax(0, 1fr) minmax(17rem, .39fr); align-items: start; gap: clamp(1rem, 2vw, 1.6rem); }
.workspace-main, .workspace-rail { display: grid; align-content: start; min-width: 0; gap: 1rem; }
.workspace-page .surface { border-radius: 1.25rem; border-color: var(--outline); }
.workspace-feedback { padding: 1.1rem; }
.workspace-feedback .button { margin-top: .75rem; }

.conversation { min-width: 0; background: #fffefa; box-shadow: 0 5px 20px #31233d08; }
.conversation-header { display: flex; align-items: center; gap: .85rem; padding: 1.15rem clamp(1rem, 2vw, 1.5rem); border-bottom: 1px solid var(--outline); }
.conversation-header > div { min-width: 0; }
.conversation-header h2 { font-size: 1.28rem; overflow-wrap: anywhere; }
.conversation-header p { margin-top: .2rem; color: var(--muted); font-size: .85rem; line-height: 1.5; }
.mentor-mark {
  display: grid; flex: none; place-items: center; width: 2.75rem; height: 2.75rem;
  border-radius: 50%; background: #e5daf0; color: #4e385f; font: italic 600 1.45rem/1 Georgia, serif;
}
.conversation :deep(.mentor-thread) { min-height: 11rem; max-height: min(43dvh, 31rem); }
.conversation :deep(.user-bubble) { background: #f0e9f8; border-color: #e4d8ed; }
.conversation :deep(.mentor-bubble) { background: #f7f4ed; border-color: #e9e3d8; }
.conversation :deep(.composer) { border-color: var(--outline); }
.conversation :deep(.composer textarea) { border-color: #a99eaf; }

.rail-card { display: grid; gap: .85rem; padding: clamp(1rem, 1.8vw, 1.4rem); }
.rail-card h2 { font-size: 1.12rem; overflow-wrap: anywhere; }
.rail-card p { margin-top: .35rem; color: var(--muted); line-height: 1.6; font-size: .9rem; overflow-wrap: anywhere; }
.direction-card { background: #eee8f5; }
.direction-card h2 { margin-top: .2rem; font-size: 1.38rem; }
.direction-card .rail-label { margin: 0; color: var(--primary); font-weight: 650; font-size: .8rem; }
.direction-card .fit-next p { margin: 0; }
.direction-card strong { color: var(--ink); }
.workspace-links { display: flex; flex-wrap: wrap; align-items: center; gap: .35rem .65rem; }
.workspace-links .button { display: inline-flex; align-items: center; justify-content: center; text-decoration: none; font-size: .875rem; }
.workspace-shortcuts { gap: .15rem 1.25rem; }
.workspace-shortcuts a { display: inline-flex; align-items: center; min-height: 2.75rem; font-weight: 600; font-size: .875rem; }

.side-chats nav { display: grid; gap: .15rem; max-height: 13rem; overflow: auto; padding: .25rem; margin: -.25rem; }
.side-chats nav a { display: flex; align-items: center; min-height: 2.75rem; padding: .45rem .7rem; border-radius: .6rem; text-decoration: none; overflow-wrap: anywhere; }
.side-chats nav a[aria-current="page"] { font-weight: 700; background: #eee7f4; }
.side-chats nav a:hover { background: #f3eef7; }
.side-form { display: grid; gap: .5rem; padding-top: .85rem; border-top: 1px solid var(--outline); }
.side-form label { font-size: .85rem; font-weight: 650; }
.side-form input { min-width: 0; width: 100%; min-height: 2.75rem; padding: .55rem .7rem; border: 1px solid #a99eaf; border-radius: .55rem; background: var(--surface); color: var(--ink); }
.side-form button { justify-self: start; }

@media (max-width: 780px) {
  .workspace-page { width: min(calc(100% - 2rem), 45rem); }
  .workspace-layout { grid-template-columns: minmax(0, 1fr); }
}
</style>
