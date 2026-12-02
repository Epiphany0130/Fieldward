<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { api, errorMessage } from '../api'
import { localDiagnosisPort } from '../localDiagnosis.mjs'
import LocalInterviewControls from '../components/LocalInterviewControls.vue'
import StudentInterviewCall from '../components/StudentInterviewCall.vue'
import { account } from '../session'
import { createWorkspaceOwnerGuard } from '../workspaceOwnerGuard.mjs'
import { initialInterviewSelection, watchInterviewTarget, type InterviewSelection } from '../interviewSetup.mjs'

interface Resume { version: number; submittedAt: string }
interface Direction { id: string; title: string }
interface Career { accountId: string; current: { directionId: string } | null; directions: Direction[] }
interface Job { job: { title: string }; match: { jobVersion: number } }
const route=useRoute()
const interviewPort=import.meta.env.DEV
  ? localDiagnosisPort(true,window.location.protocol,window.location.hostname,import.meta.env.VITE_FIELDWARD_INTERVIEW_PORT)
  : undefined
const busy=ref(false)
const guard=createWorkspaceOwnerGuard(() => account.value?.id)
const resumes=ref<Resume[]>([]), directions=ref<Direction[]>([]), jobs=ref<Job[]>([])
const selection=ref<InterviewSelection>({ resumeVersion:undefined,kind:'direction',jobVersion:undefined,directionId:'',unavailable:false })
const mode=ref<'PHONE' | 'VIDEO'>('PHONE')
const loading=ref(false), error=ref('')
async function load() {
  const token=guard.beginLoad()
  if (!token.owner) return
  loading.value=true; error.value=''
  try {
    const [versions,career,availableJobs]=await Promise.all([api<Resume[]>('/resume/versions'),api<Career>('/career'),api<Job[]>('/jobs/matches')])
    if (!guard.current(token)) return
    if (career.accountId!==token.owner) throw new Error('当前登录账号已变更，请重新打开页面。')
    resumes.value=versions; directions.value=career.directions; jobs.value=availableJobs
    selection.value=initialInterviewSelection(route.query,versions,career.directions,availableJobs,career.current?.directionId)
  } catch (e) { if (guard.current(token)) error.value=errorMessage(e) }
  finally { if (guard.current(token)) loading.value=false }
}
watch(() => account.value?.id, () => {
  guard.invalidate(); busy.value=false; resumes.value=[]; directions.value=[]; jobs.value=[]; error.value=''; loading.value=false
  selection.value={resumeVersion:undefined,kind:'direction',jobVersion:undefined,directionId:'',unavailable:false}
  if (account.value) void load()
}, {immediate:true,flush:'sync'})
watchInterviewTarget(() => [route.query.jobVersion, route.query.directionId], () => {
  if (account.value) void load()
})
onBeforeUnmount(() => guard.invalidate())
</script>

<template>
  <main id="main" tabindex="-1" class="page interview-setup">
    <RouterLink :to="{name:'workspace'}">返回工作台</RouterLink>
    <h1>准备模拟面试</h1>
    <p>选择要练习的岗位或职业方向，以及面试时使用的简历版本。</p>
    <p v-if="loading" role="status">正在读取面试资料…</p>
    <p v-if="error" role="alert">{{ error }} <button type="button" @click="load">重试</button></p>
    <template v-if="!loading && !error">
      <p v-if="selection.unavailable" role="alert">所选岗位已更新或不再开放，请重新选择岗位。</p>
      <label>简历版本 <select v-model="selection.resumeVersion" :disabled="busy"><option :value="undefined">请选择简历</option><option v-for="item in resumes" :key="item.version" :value="item.version">版本 {{ item.version }}</option></select></label>
      <p v-if="!resumes.length">请先创建或上传简历。</p>
      <fieldset :disabled="busy"><legend>面试目标</legend>
        <label><input v-model="selection.kind" type="radio" value="direction"> 职业方向</label>
        <label><input v-model="selection.kind" type="radio" value="job"> 具体岗位</label>
        <label v-if="selection.kind==='direction'">选择方向 <select v-model="selection.directionId"><option value="">请选择</option><option v-for="item in directions" :key="item.id" :value="item.id">{{ item.title }}</option></select></label>
        <label v-else>选择岗位 <select v-model="selection.jobVersion" @change="selection.unavailable=false"><option :value="undefined">请选择</option><option v-for="item in jobs" :key="item.match.jobVersion" :value="item.match.jobVersion">{{ item.job.title }}</option></select></label>
      </fieldset>
      <fieldset :disabled="busy"><legend>面试方式</legend>
        <label><input v-model="mode" type="radio" value="PHONE"> 电话</label>
        <label><input v-model="mode" type="radio" value="VIDEO"> 视频</label>
      </fieldset>
      <LocalInterviewControls v-if="interviewPort" :key="account?.id" :port="interviewPort" :mode="mode" :selection="selection" @busy="busy=$event" />
      <StudentInterviewCall v-else-if="account" :key="account.id" :owner="account.id" :mode="mode" :selection="selection"
        @busy="busy=$event" @restore="(restored, restoredMode) => { selection=restored; mode=restoredMode }" />
      <RouterLink :to="{name:'realtime-preview'}">检查音视频设备</RouterLink>
    </template>
  </main>
</template>
<style scoped>
.interview-setup { width:min(100% - 2rem, 48rem); line-height:1.6; }
fieldset { margin:1rem 0; display:grid; gap:.5rem; }
label { display:block; margin:.5rem 0; }
button, select { min-height:44px; }
</style>
