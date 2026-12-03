<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onDeactivated, onMounted, ref, shallowRef } from 'vue'
import { ApiError, api, errorMessage } from '../api'
import { streamMentor, type MentorHistory, type MentorTurn, type StudentMessage } from '../mentor'
import MentorDirectionChange from './MentorDirectionChange.vue'
import MentorMarkdown from './MentorMarkdown.vue'
import DesktopCall from './DesktopCall.vue'
import MentorForgetPicker from './MentorForgetPicker.vue'

const props = defineProps<{ accountId: string; sideId: string | null; readOnly?: boolean; topicTitle?: string }>()
const emit = defineEmits<{ expired: []; directionChanged: []; refreshAfterForget: [notice: string] }>()
const turns = ref<MentorTurn[]>([])
const loading = ref(true)
const loadingEarlier = ref(false)
const ready = ref(false)
const available = ref(false)
const message = ref('')
const capabilityNotice = ref('')
const choosingScope = ref(false)
const forgetProposal = ref<string>()
const draft = ref('')
const editSeed = ref<StudentMessage>()
const syncing = ref(false)
const partial = ref('')
const active = ref<MentorTurn | null>(null)
const pending = ref<StudentMessage | null>(null)
const currentRequest = ref<string>()
const aborter = shallowRef<AbortController>()
const nextBefore = ref<string | null>(null)
const thread = ref<HTMLElement>()
const compose = ref<HTMLTextAreaElement>()
const busy = computed(() => Boolean(active.value || aborter.value))
const canSend = computed(() => ready.value && !busy.value && !syncing.value && !pending.value && draft.value.trim())
const mode = ref<'TEXT'|'PHONE'|'VIDEO'>('TEXT')
const latestTutorReply = computed(() => [...turns.value].reverse().find(turn => turn.status==='COMPLETED' && turn.mentorReply))
const lessonPrompt = computed(() => latestTutorReply.value?.mentorReply || `你想从「${props.topicTitle}」的哪一部分开始？`)
const presentation = ref('')
function changeMode(next: 'TEXT'|'PHONE'|'VIDEO') {
  mode.value = next
  presentation.value = ''
}
function submitPoints(points: string) {
  if (!props.topicTitle || mode.value==='TEXT' || !available.value || pending.value || !points.trim()) return
  void send({requestId:crypto.randomUUID(),content:points.trim()})
}
onDeactivated(() => changeMode('TEXT'))
let poll: number | undefined
let unmounted = false

function merge(incoming: MentorTurn[]) {
  const items = new Map(turns.value.map((turn) => [turn.requestId, turn]))
  for (const turn of incoming) items.set(turn.requestId, turn)
  turns.value = [...items.values()].sort((a, b) => a.id.length - b.id.length || a.id.localeCompare(b.id))
  if (pending.value && items.has(pending.value.requestId)) pending.value = null
}

function nearEnd() {
  const pane = thread.value
  return !pane || pane.scrollHeight - pane.scrollTop - pane.clientHeight <= 88
}

async function scrollToEnd() {
  await nextTick()
  if (thread.value) thread.value.scrollTop = thread.value.scrollHeight
}

function schedulePoll() {
  window.clearTimeout(poll)
  if (!unmounted && active.value && !aborter.value) {
    poll = window.setTimeout(() => void syncHistory(), 1800)
  }
}

function handleError(error: unknown) {
  if (error instanceof ApiError && error.status === 401) emit('expired')
  else if (error instanceof ApiError && error.status === 503 && !available.value) message.value = '模型未配置，暂时无法处理这条消息。可发送明确的投递进度，或返回编辑。'
  else if (!(error instanceof DOMException && error.name === 'AbortError')) message.value = errorMessage(error)
}

async function syncHistory(watch = active.value?.requestId, before?: string) {
  if (syncing.value || unmounted) return
  syncing.value = true
  if (before) loadingEarlier.value = true
  const shouldScroll = !ready.value || nearEnd()
  const oldHeight = thread.value?.scrollHeight ?? 0
  try {
    const query = new URLSearchParams()
    if (props.sideId) query.set('side', props.sideId)
    if (watch) query.set('watch', watch)
    if (before) query.set('before', before)
    const snapshot = await api<MentorHistory>(`/mentor/turns?${query}`)
    if (unmounted) return
    if (snapshot.accountId !== props.accountId) {
      throw new ApiError(403, '登录账号已变更，请刷新页面。')
    }
    const records = [...snapshot.turns]
    if (snapshot.watched) records.push(snapshot.watched)
    if (snapshot.active) records.push(snapshot.active)
    merge(records)
    active.value = snapshot.active ?? turns.value.find(({ status }) => status === 'STREAMING') ?? null
    available.value = snapshot.available
    if (!ready.value || before) nextBefore.value = snapshot.nextBefore
    ready.value = true
    if (before) {
      await nextTick()
      if (thread.value) thread.value.scrollTop += thread.value.scrollHeight - oldHeight
    } else if (shouldScroll) {
      void scrollToEnd()
    }
  } catch (error) {
    if (!unmounted) handleError(error)
  } finally {
    loading.value = false
    loadingEarlier.value = false
    syncing.value = false
    schedulePoll()
  }
}

async function send(input: StudentMessage) {
  if (busy.value || !ready.value || syncing.value) return
  message.value = ''
  capabilityNotice.value = ''
  choosingScope.value = false
  forgetProposal.value = undefined
  if (!turns.value.some(({ requestId }) => requestId === input.requestId)) pending.value = input
  currentRequest.value = input.requestId
  partial.value = ''
  const controller = new AbortController()
  aborter.value = controller
  window.clearTimeout(poll)
  void scrollToEnd()

  try {
    await streamMentor(props.accountId, props.sideId, input, controller.signal, (event) => {
      if (unmounted) return
      const shouldScroll = nearEnd()
      if (event.name === 'notice') {
        capabilityNotice.value = event.text
        choosingScope.value = event.chooseScope === true
        forgetProposal.value = event.forgetProposal
        if (event.historyChanged) emit('refreshAfterForget', event.text)
        pending.value = null
      } else if (event.name === 'delta') {
        partial.value += event.text
      } else {
        merge([event.turn])
        if (event.name === 'done' && event.turn.directionChange) void syncHistory()
        active.value = event.turn.status === 'STREAMING' ? event.turn : null
        if (event.name !== 'turn') partial.value = ''
      }
      if (shouldScroll) void scrollToEnd()
    })
  } catch (error) {
    if (!unmounted) {
      if (input.content.startsWith('确认遗忘 ')) {
        const notice = error instanceof ApiError && error.status === 409 ? error.message
          : '未收到有效的遗忘确认回执，请核对重新加载后的资料。'
        emit('refreshAfterForget', notice)
        return
      }
      handleError(error)
      partial.value = ''
      await syncHistory(input.requestId)
    }
  } finally {
    aborter.value = undefined
    currentRequest.value = undefined
    partial.value = ''
    schedulePoll()
  }
}

function previewSelection(items: string[]) {
  void send({ requestId: crypto.randomUUID(), content: '预览遗忘 ' + items.join('，') })
}

function decideForget(confirm: boolean) {
  if (forgetProposal.value) void send({
    requestId: crypto.randomUUID(),
    content: (confirm ? '确认遗忘 ' : '取消遗忘 ') + forgetProposal.value,
  })
}

function submit() {
  if (!canSend.value) return
  const content = draft.value.trim()
  const requestId = editSeed.value?.content === content ? editSeed.value.requestId : crypto.randomUUID()
  draft.value = ''
  editSeed.value = undefined
  void send({ requestId, content })
}

function onEnter(event: KeyboardEvent) {
  if (event.shiftKey || event.ctrlKey || event.metaKey || event.altKey || event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  if (!event.repeat) submit()
}

function retry(turn: MentorTurn) {
  if (turn.studentMessage !== null) void send({ requestId: turn.requestId, content: turn.studentMessage })
}

function resumeEditing() {
  if (!pending.value) return
  editSeed.value = pending.value
  changeMode('TEXT')
  draft.value = pending.value.content
  pending.value = null
  message.value = ''
  void nextTick(() => compose.value?.focus())
}

defineExpose({ reloadHistory })
function reloadHistory() {
  loading.value = !ready.value
  message.value = ''
  void syncHistory()
}

function startResumeReview() {
  if (!ready.value || !available.value || busy.value || pending.value || syncing.value) return
  void send({ requestId: crypto.randomUUID(), content: '请复盘我当前的正式简历。先引用与求职最相关的一段真实经历，再问我一个关于实际分工的问题。如果资料不足，请说明。' })
}

onMounted(() => void syncHistory())
onBeforeUnmount(() => {
  unmounted = true
  window.clearTimeout(poll)
  aborter.value?.abort()
})
</script>

<template>
  <div class="mentor-chat">
    <div ref="thread" class="mentor-thread" aria-label="对话记录" tabindex="0">
      <p v-if="loading" class="muted" role="status">正在读取对话…</p>
      <button v-if="nextBefore" type="button" class="button button-quiet earlier"
              :disabled="loadingEarlier || busy || syncing" @click="syncHistory(undefined, nextBefore)">
        {{ loadingEarlier ? '加载中…' : '加载较早消息' }}
      </button>
      <div v-if="!readOnly && ready && !turns.length && !pending" class="thread-empty">
        <h3>想从哪里开始？</h3>
        <p v-if="sideId">在这里深入讨论一个话题。明确的求职目标、经历和偏好会沉淀到共享记忆。</p>
        <template v-else>
          <p>可以从正式简历开始复盘，也可以先聊想找的实习。</p>
        </template>
      </div>
      <ol v-if="turns.length || pending" class="turns">
        <li v-for="turn in turns" :key="turn.requestId" class="turn">
          <article v-if="turn.studentMessage !== null" class="bubble user-bubble" aria-label="你的消息">
            <p>{{ turn.studentMessage }}</p>
          </article>
          <article v-if="turn.status === 'COMPLETED'" class="bubble mentor-bubble" aria-label="Mentor 回复">
            <MentorMarkdown :content="turn.mentorReply ?? ''" />
            <MentorDirectionChange v-if="!sideId && !readOnly && turn.directionChange" :key="turn.directionChange.id"
                :owner="accountId" :action="turn.directionChange" @confirmed="emit('directionChanged')" @expired="emit('expired')" />
            <details v-if="turn.sources?.length" class="mentor-sources">
              <summary>查看本轮资料来源（{{ turn.sources.length }}）</summary>
              <ol>
                <li v-for="source in turn.sources" :key="source.id">
                  <strong>[{{ source.id }}]</strong>
                  <a v-if="source.href" :href="source.href">{{ source.label }}</a>
                  <span v-else>{{ source.label }}</span>
                  <p>{{ source.excerpt }}</p>
                </li>
              </ol>
            </details>
          </article>
          <article v-else-if="turn.status === 'STREAMING'" class="bubble mentor-bubble" aria-label="Mentor 正在回复">
            <MentorMarkdown v-if="turn.requestId === currentRequest && partial" :content="partial" />
            <p v-else class="muted">正在生成回复…</p>
          </article>
          <div v-else class="turn-feedback">
            <span>这次回复已中断。</span>
            <button type="button" class="button button-quiet" :disabled="busy || syncing || Boolean(pending)" @click="retry(turn)">重试回复</button>
          </div>
        </li>
        <li v-if="pending" class="turn">
          <article class="bubble user-bubble" :aria-label="aborter ? '正在发送的消息' : '待确认发送的消息'">
            <p>{{ pending.content }}</p>
          </article>
          <div v-if="!aborter" class="turn-feedback">
            <button type="button" class="button button-quiet" :disabled="busy || syncing" @click="send(pending)">重试发送</button>
            <button type="button" class="button button-quiet" :disabled="busy" @click="resumeEditing">返回编辑</button>
          </div>
        </li>
      </ol>
    </div>
    <div v-if="capabilityNotice" class="notice chat-notice" role="status">
      <p class="forget-preview">{{ capabilityNotice }}</p>
      <div v-if="forgetProposal" class="composer-actions">
        <button type="button" class="button button-quiet" :disabled="busy || syncing"
                @click="decideForget(false)">取消遗忘</button>
        <button type="button" class="button button-primary" :disabled="busy || syncing"
                @click="decideForget(true)">确认遗忘所列资料</button>
      </div>
    </div>
    <MentorForgetPicker v-if="choosingScope && !sideId && !readOnly" :account-id="accountId" :turns="turns"
          :earlier="Boolean(nextBefore)" :busy="busy || syncing" @expired="emit('expired')" @close="choosingScope = false"
          @earlier="nextBefore && syncHistory(undefined, nextBefore)"
          @preview="previewSelection" />
    <div v-if="message" class="chat-notice">
      <p class="notice notice-error" role="alert">{{ message }}</p>
      <button v-if="!busy" type="button" class="button button-quiet" @click="reloadHistory">重新加载对话</button>
    </div>
    <p v-if="ready && !available" class="notice chat-notice setup-notice" role="status">当前环境尚未配置 Mentor 模型。仍可发送明确的投递进度，例如“我已投递岗位全名”；也可以预览要遗忘的资料。</p>
    <section v-if="topicTitle && !readOnly" aria-label="知识点讲练方式" class="topic-call">
      <div class="composer-actions" aria-label="讲练方式">
        <button type="button" class="button button-quiet" :aria-pressed="mode==='TEXT'" @click="changeMode('TEXT')">文字讲练</button>
        <button type="button" class="button button-quiet" :aria-pressed="mode==='PHONE'" :disabled="!available || !ready" @click="changeMode('PHONE')">电话讲练</button>
        <button type="button" class="button button-quiet" :aria-pressed="mode==='VIDEO'" :disabled="!available || !ready" @click="changeMode('VIDEO')">视频讲练</button>
      </div>
      <template v-if="mode!=='TEXT'">
        <p>确认的回答要点会发到这个知识点旁聊，每次 Mentor 回复按普通聊天结算积分。</p>
        <DesktopCall :key="latestTutorReply?.requestId" :question="lessonPrompt" :mode="mode"
          :busy="!ready || busy || syncing || Boolean(pending)" @answer="submitPoints"
          @error="message=$event" @presentation="presentation=$event" />
        <p v-if="presentation">视频练习建议：{{ presentation }}</p>
        <button type="button" class="button" @click="changeMode('TEXT')">结束通话</button>
      </template>
    </section>
    <form v-if="!readOnly && mode==='TEXT'" class="composer" @submit.prevent="submit">
      <label class="field">
        <span>给 Mentor 发消息</span>
        <textarea ref="compose" v-model="draft" rows="3" maxlength="4000" @keydown.enter="onEnter"
                  :disabled="!ready || Boolean(pending)" placeholder="例如：我想准备 Java 后端实习，应该从哪开始？" />
      </label>
      <div class="composer-actions">
        <button v-if="!sideId" type="button" class="button button-quiet" :disabled="!ready || !available || busy || syncing || Boolean(pending)"
                @click="startResumeReview">复盘当前简历</button>
        <button v-if="!sideId && !choosingScope && !forgetProposal" type="button" class="button button-quiet"
                :disabled="!ready || busy || syncing || Boolean(pending)" @click="choosingScope = true">选择要遗忘的资料</button>
        <span class="muted" role="status">{{ busy ? 'Mentor 正在处理本轮对话' : '' }}</span>
        <button v-if="aborter" type="button" class="button button-quiet" @click="aborter.abort()">停止接收</button>
        <button v-else type="submit" class="button button-primary" :disabled="!canSend">发送消息</button>
      </div>
    </form>
  </div>
</template>

<style scoped>
.forget-preview { white-space: pre-wrap; overflow-wrap: anywhere; }
.topic-call { padding: 1rem; border-top: 1px solid var(--border); }
.topic-call [aria-pressed="true"] { font-weight: 700; text-decoration: underline; }
.mentor-chat { display: grid; min-width: 0; }
.mentor-thread { min-height: 15rem; max-height: min(54dvh, 38rem); overflow: auto; padding: clamp(.9rem, 3vw, 1.35rem); }
.mentor-thread:focus-visible { outline-offset: -4px; }
.muted { color: var(--muted); }
.thread-empty { padding: .7rem 0; }
.thread-empty h3 { margin: 0 0 .4rem; font-size: 1.15rem; }
.thread-empty p { color: var(--muted); line-height: 1.6; }
.earlier { display: block; margin: 0 auto .85rem; }
.turns { display: grid; gap: 1.15rem; margin: 0; padding: 0; list-style: none; }
.turn { display: grid; gap: .65rem; min-width: 0; }
.bubble { min-width: 0; max-width: min(100%, 44rem); padding: .65rem .8rem; border-radius: .65rem; overflow-wrap: anywhere; }
.user-bubble p, .mentor-sources p { white-space: pre-wrap; line-height: 1.65; }
.user-bubble { justify-self: end; background: #eee6f6; border: 1px solid #e1d5eb; }
.mentor-bubble { justify-self: start; background: #f9f7f5; border: 1px solid #e9e3e6; }
.mentor-sources { margin-top: .65rem; padding-top: .55rem; border-top: 1px solid var(--outline); font-size: .85rem; }
.mentor-sources summary { cursor: pointer; color: var(--primary); }
.mentor-sources ol { display: grid; gap: .55rem; padding-left: 1.3rem; margin: .65rem 0 0; }
.mentor-sources li strong { margin-right: .4rem; }
.mentor-sources p { margin-top: .15rem; color: var(--muted); }
.turn-feedback { display: flex; justify-content: start; align-items: center; flex-wrap: wrap; gap: .4rem; color: var(--muted); font-size: .87rem; }
.chat-notice { display: flex; align-items: center; gap: .5rem; flex-wrap: wrap; margin: 0 .9rem .7rem; }
.chat-notice .notice { flex: 1 1 12rem; }
.setup-notice { background: #f4eff6; color: var(--muted); }
.composer { display: grid; gap: .55rem; border-top: 1px solid var(--outline); padding: .8rem .9rem; }
.composer textarea { resize: vertical; line-height: 1.55; }
.composer-actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: .5rem; }
.composer-actions span { margin-right: auto; font-size: .8rem; }
@media (max-width: 680px) {
  .mentor-thread { max-height: 51dvh; }
}
</style>
