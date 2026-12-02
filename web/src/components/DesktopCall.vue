<script setup lang="ts">
import { onBeforeUnmount, onDeactivated, onMounted, ref, watch } from 'vue'
import { requestApi, errorMessage } from '../api'
import { makePcmCapture, sampleLighting } from '../browserPhone.mjs'
import { desktopRecording } from '../desktopRecording.mjs'
import { questionPlayback } from '../questionPlayback.mjs'
import { account } from '../session'
import { observeSessionChanges } from '../sessionSignal.mjs'

const props = defineProps<{question:string; busy:boolean; mode:'PHONE'|'VIDEO'}>()
const emit = defineEmits<{answer:[points:string]; presentation:[advice:string]; error:[message:string]}>()
const stage = ref<'idle'|'requesting'|'speaking'|'processing'>('idle')
const points = ref('')
const notice = ref('')
const preview = ref<HTMLVideoElement>()
const player = ref<HTMLAudioElement>()
let playback: ReturnType<typeof questionPlayback> | undefined
const edit = ref(false)
let media: ReturnType<typeof desktopRecording> | undefined
let camera: MediaStream | undefined
let frame: MediaStream | undefined
let controller: AbortController | undefined
let timer: ReturnType<typeof setTimeout> | undefined
let generation = 0
let removeListener: (()=>void) | undefined

function clearDevices() {
  clearTimeout(timer)
  media?.cancel()
  media = undefined
  camera?.getTracks().forEach(track => track.stop())
  frame?.getTracks().forEach(track => track.stop())
  camera = frame = undefined
  if (preview.value) preview.value.srcObject = null
}
function reset() {
  generation++
  controller?.abort()
  clearDevices()
  playback?.stop()
  stage.value = 'idle'
  points.value = notice.value = ''
  edit.value = false
}
function speak() {
  if (!document.hidden && stage.value==='idle') void playback?.speak(props.question)
}
async function start() {
  if (stage.value !== 'idle' || props.busy) return
  const epoch = ++generation
  controller = new AbortController()
  const signal = controller.signal
  playback?.stop()
  stage.value = 'requesting'
  notice.value = ''
  try {
    if (props.mode === 'VIDEO') {
      const stream = await navigator.mediaDevices.getUserMedia({video:true, audio:false})
      if (signal.aborted) { stream.getTracks().forEach(t=>t.stop()); return }
      camera = stream
      if (preview.value) { preview.value.srcObject = stream; await preview.value.play() }
      const sample = stream.clone()
      frame = sample
      const timeout = AbortSignal.timeout(6000)
      void sampleLighting(sample, AbortSignal.any([signal, timeout])).then(({lighting,framing})=>{
        if (generation !== epoch) return
        const lights:Record<string,string> = {DARK:'建议增加面部照明',BRIGHT:'建议降低正面光源亮度',BACKLIT:'建议避免背光',EVEN:'画面光照均匀'}
        const frames:Record<string,string> = {FRAMED:'头肩入镜',EDGE:'建议调整镜头位置',TILTED:'建议保持肩线自然',UNASSESSED:'肩部构图未评估'}
        emit('presentation', [lights[lighting],frames[framing]].filter(Boolean).join('，'))
      }).catch(()=>{}).finally(()=>sample.getTracks().forEach(t=>t.stop()))
    }
    if (signal.aborted) return
    media = desktopRecording(c=>navigator.mediaDevices.getUserMedia(c), makePcmCapture)
    await media.start()
    if (signal.aborted) return
    stage.value = 'speaking'
    timer = setTimeout(()=>void finish(), 89_000)
  } catch {
    if (generation !== epoch) return
    clearDevices()
    stage.value = 'idle'
    notice.value = '设备未就绪，请检查浏览器的麦克风或摄像头权限后重试，也可以输入回答要点。'
  }
}
async function finish() {
  if (stage.value !== 'speaking' || !media) return
  const epoch = generation
  const blob = media.finish()
  clearDevices()
  stage.value = 'processing'
  try {
    const response = await requestApi('/desktop-voice/points','POST',blob,'application/json',controller?.signal)
    const result = await response.json()
    if (generation !== epoch) return
    points.value = result.points
    edit.value = true
    notice.value = '请核对要点，确认后发给 Mentor。'
  } catch (e) {
    if (generation !== epoch) return
    notice.value = errorMessage(e)
    edit.value = true
  } finally { if (generation === epoch) stage.value = 'idle' }
}
function submit() {
  const value = points.value.trim()
  if (!props.busy && stage.value === 'idle' && value && value.length <= 320) emit('answer', value)
}
watch(()=>[props.question,props.mode],()=>{reset(); speak()})
function backgrounded() {
  if (!document.hidden) return
  if (stage.value !== 'idle') reset()
  else playback?.stop()
}
onMounted(()=>{
  removeListener=observeSessionChanges(reset)
  document.addEventListener('visibilitychange',backgrounded)
  window.addEventListener('pagehide',reset)
  if (player.value) {
    const owner = account.value?.id
    playback = questionPlayback({engine:window.speechSynthesis,player:player.value,
      utterance:text => new SpeechSynthesisUtterance(text),
      load:async (question,signal) => {
        if (!owner || owner!==account.value?.id) throw Error('登录状态已变更')
        const response = await requestApi('/desktop-voice/question-audio','POST',{accountId:owner,question},'audio/wav',signal)
        return response.blob()
      },
      status:message => { notice.value=message },
    })
  }
  speak()
})
onDeactivated(reset)
onBeforeUnmount(()=>{
  removeListener?.()
  document.removeEventListener('visibilitychange',backgrounded)
  window.removeEventListener('pagehide',reset)
  reset()
})
</script>

<template>
  <section aria-label="语音回答" class="desktop-call">
    <audio ref="player" preload="none" aria-label="问题朗读"></audio>
    <video v-if="mode === 'VIDEO'" v-show="stage === 'requesting' || stage === 'speaking'" ref="preview" aria-label="本机摄像头预览" muted playsinline></video>
    <p>{{ mode === 'VIDEO' ? '摄像头仅在本机预览，画面建议不计入能力分。' : '' }}语音在本机转成要点，你确认后再提交。</p>
    <div class="call-actions">
      <button class="button" type="button" :disabled="busy || stage !== 'idle'" @click="speak()">朗读问题</button>
      <button v-if="stage === 'idle'" class="button button-primary" type="button" :disabled="busy" @click="start">开始说话</button>
      <button v-if="stage === 'speaking'" class="button button-primary" type="button" @click="finish">结束说话</button>
      <button v-if="stage === 'idle' && !edit" type="button" class="button" :disabled="busy" @click="edit=true">输入回答要点</button>
    </div>
    <p v-if="stage === 'requesting' || stage === 'processing' || stage === 'speaking'" role="status">{{ stage === 'processing' ? '正在本机整理回答要点…' : stage === 'speaking' ? '正在收音，单次最长 90 秒。' : '正在请求设备权限…' }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <form v-if="edit && stage === 'idle'" @submit.prevent="submit">
      <label>本轮回答要点<textarea v-model="points" :disabled="busy" maxlength="320" rows="3" required /></label>
      <button class="button button-primary" type="submit" :disabled="busy || !points.trim()">确认并提交要点</button>
    </form>
  </section>
</template>

<style scoped>
.desktop-call video { display:block; width:min(100%, 22rem); border-radius:.6rem; transform:scaleX(-1); }
.call-actions { display:flex; flex-wrap:wrap; gap:.65rem; }
.desktop-call form { margin-top:1rem; }
.desktop-call textarea { display:block; width:100%; margin:.45rem 0 .7rem; }
</style>
