<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api, errorMessage } from '../api'
import { account } from '../session'
import { observeSessionChanges } from '../sessionSignal.mjs'
import { browserPhone } from '../browserPhone.mjs'
import CallCreditStatus from './CallCreditStatus.vue'

const props=defineProps<{ owner: string; side: string; port: number }>()
const emit=defineEmits<{ saved: [] }>()
const mode=ref<'TEXT'|'PHONE'|'VIDEO'>('TEXT')
const phase=ref<'idle'|'starting'|'ready'|'recording'|'waiting'|'review'|'saving'>('idle')
const instruction=ref(''), status=ref('')
const preview=ref<HTMLVideoElement>()
let epoch=0, sessionId='', invalidated=false
let speech: SpeechSynthesisUtterance | undefined

function silence() {
  if (speech) { window.speechSynthesis.cancel(); speech=undefined }
}
function teach(text: string) {
  instruction.value=text
  silence()
  const voice=window.speechSynthesis?.getVoices().find(v=>v.localService && /^zh/i.test(v.lang))
  if (voice) {
    speech=new SpeechSynthesisUtterance(text)
    speech.voice=voice
    speech.lang=voice.lang
    window.speechSynthesis.speak(speech)
  }
}
const uncertain='保存结果待确认，请重新加载本旁聊。'
const pcm=browserPhone({
  readyTimeoutMs:40000,
  previewVideo(stream) { if (preview.value) preview.value.srcObject=stream ? new MediaStream(stream.getVideoTracks()) : null },
  onPlaybackError() { status.value='可在下方阅读讲练提示。' },
  onQuestion:teach,
  onTurnComplete(text) { teach(text); phase.value='review' },
  onStatus(text) {
    if (phase.value==='saving' && text===uncertain) {
      close()
      mode.value='TEXT'
      emit('saved')
      status.value=text
    } else if (phase.value==='saving') status.value=text
    else if (!pcm.socket && !['idle','starting'].includes(phase.value)) {
      close()
      status.value='连接中断，请在积分记录中核对后重试。'
    }
  },
  onCompleted() {
    if (phase.value!=='saving' || props.owner!==account.value?.id || invalidated) return
    sessionId=''
    close()
    mode.value='TEXT'
    status.value='学习要点已保存到本旁聊。'
    emit('saved')
  },
  reportLabels:{uncertain,completed:'学习要点已保存。',generating:'正在保存学习要点…'},
})
async function release(id: string) {
  if (props.owner!==account.value?.id) return
  try { await api('/realtime/local-learning/'+id+'/cancel','POST',{accountId:props.owner}) }
  catch { /* Abandoned local test reservations also expire on the server. */ }
}
function close() {
  ++epoch
  const id=sessionId, saving=phase.value==='saving'
  sessionId=''
  silence()
  pcm.stop()
  phase.value='idle'
  instruction.value=''
  if (id && !saving) void release(id)
}
function choose(next: 'TEXT'|'PHONE'|'VIDEO') {
  if (phase.value==='saving') return
  close()
  status.value=''
  mode.value=next
}
async function begin() {
  if (invalidated || account.value?.id!==props.owner || phase.value!=='idle' || mode.value==='TEXT') return
  const generation=++epoch
  phase.value='starting'
  status.value='正在连接设备…'
  try {
    const open=await api<{id:string;grant:string}>('/realtime/local-learning','POST',{
      accountId:props.owner,sideId:props.side,mode:mode.value,requestId:crypto.randomUUID(),
    })
    if (epoch!==generation || account.value?.id!==props.owner) { await release(open.id); return }
    sessionId=open.id
    await pcm.connectReady({port:props.port,account:Number(props.owner),session:open.id,grant:open.grant,mode:mode.value})
    if (epoch!==generation) return
    phase.value='ready'
    status.value='请读题或听取本机朗读后回答，每段最长 10 秒。'
  } catch (error) {
    if (epoch!==generation) return
    const id=sessionId
    sessionId=''
    close()
    const failed=epoch
    if (id) await release(id)
    if (epoch===failed) status.value=errorMessage(error)+(id ? ' 请检查设备权限和本地服务。' : '')
  }
}
function speak() { silence(); pcm.startTurn(); phase.value='recording' }
function end() { pcm.endTurn(); phase.value='waiting' }
function save() { phase.value='saving'; silence(); pcm.completeDiagnosis() }
function leave() { choose('TEXT') }
function invalidate() { invalidated=true; close(); window.location.reload() }
async function verifyOwner() {
  if (!sessionId) return
  const generation=epoch
  try {
    const verified=await api<{id:string}>('/auth/me')
    if (generation===epoch && verified.id!==props.owner) invalidate()
  } catch { if (generation===epoch) close() }
}
const unsubscribe=observeSessionChanges(invalidate)
watch(()=>account.value?.id,close,{flush:'sync'})
onMounted(()=>{
  window.addEventListener('pagehide',close)
  window.addEventListener('focus',verifyOwner)
})
onBeforeUnmount(()=>{
  unsubscribe()
  window.removeEventListener('pagehide',close)
  window.removeEventListener('focus',verifyOwner)
  close()
})
</script>

<template>
  <section aria-label="知识点通话">
    <div v-if="phase==='idle'" class="learning-modes">
      <button type="button" :aria-pressed="mode==='TEXT'" @click="choose('TEXT')">文字旁聊</button>
      <button type="button" :aria-pressed="mode==='PHONE'" @click="choose('PHONE')">电话讲练</button>
      <button type="button" :aria-pressed="mode==='VIDEO'" @click="choose('VIDEO')">视频讲练</button>
    </div>
    <template v-if="mode!=='TEXT'">
      <p>本地讲练使用麦克风和合成提示音，可用的本机中文语音会朗读题目。文字 Mentor 根据本知识点的课程和近期讲解出题。新练习生成后即按普通学习费率结算一次。模型暂时不可用时，可免费复习本旁聊已有的文字讲解。设备权限未获准会释放预留。语音和视频只在本地处理，旁聊仅保存简短复习要点。能力通过情况由独立核验决定。</p>
      <p v-if="mode==='VIDEO'">你可以对着本机预览练习表达，摄像头画面只在设备上显示。</p>
      <video v-if="mode==='VIDEO' && phase!=='idle'" ref="preview" muted autoplay playsinline aria-label="本机摄像头预览" />
      <p v-if="instruction">{{ instruction }}</p>
      <CallCreditStatus v-if="!['idle','starting','saving'].includes(phase)" :owner="owner" stage="LEARNING" />
      <button v-if="phase==='idle'" type="button" @click="begin">开始知识点讲练</button>
      <button v-if="phase==='ready'" type="button" @click="speak">开始回答</button>
      <button v-if="phase==='recording'" type="button" @click="end">结束回答</button>
      <button v-if="phase==='review'" type="button" @click="save">保存要点并返回旁聊</button>
      <button v-if="phase!=='saving'" type="button" @click="leave">返回文字旁聊</button>
    </template>
    <p v-if="status" role="status">{{ status }}</p>
  </section>
</template>

<style scoped>
.learning-modes { display:flex; flex-wrap:wrap; gap:.5rem; }
button[aria-pressed="true"] { font-weight:700; }
video { display:block; max-width:min(100%,24rem); }
</style>
