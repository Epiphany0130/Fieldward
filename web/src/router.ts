import { createRouter, createWebHistory } from 'vue-router'
import { diagnosisPort } from './diagnosisConfig'
import { account, restoreSession } from './session'

export function accountHome() {
  return { name: account.value?.role === 'ADMIN' ? 'admin-users' : 'workspace' }
}

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'home', component: () => import('./views/HomeView.vue'), meta: { title: 'AI 求职导师' } },
    { path: '/login', name: 'login', component: () => import('./views/AuthView.vue'), meta: { title: '登录' } },
    { path: '/register', name: 'register', component: () => import('./views/AuthView.vue'), meta: { title: '注册' } },
    { path: '/resume/edit', name: 'resume-draft', component: () => import('./views/ResumeDraftView.vue'), meta: { title: '简历制作', role: 'STUDENT' } },
    { path: '/resume/upload', name: 'resume-upload', component: () => import('./views/ResumeUploadView.vue'), meta: { title: '上传简历', role: 'STUDENT' } },
    { path: '/resume/final', name: 'resume-final', component: () => import('./views/ResumeFinalView.vue'), meta: { title: '简历成稿', role: 'STUDENT' } },
    { path: '/workspace/diagnosis', name: 'diagnosis', component: diagnosisPort
      ? () => import('./views/DiagnosisView.vue') : () => import('./views/StudentDiagnosisView.vue'),
      meta: { title: '方向诊断', role: 'STUDENT' } },
    { path: '/workspace/realtime-preview', name: 'realtime-preview', component: () => import('./components/RealtimeSession.vue'), meta: { title: '音视频设备检查', role: 'STUDENT' } },
    { path: '/workspace/messages/:id', name: 'mentor-message-source', component: () => import('./views/MentorMessageSourceView.vue'), meta: { title: '原始留言', role: 'STUDENT' } },
    { path: '/workspace/credits', name: 'credits', component: () => import('./views/CreditsView.vue'), meta: { title: '我的积分', role: 'STUDENT' } },
    { path: '/workspace/interview', name: 'interview-setup', component: () => import('./views/InterviewSetupView.vue'), meta: { title: '准备模拟面试', role: 'STUDENT' } },
    { path: '/workspace/interview-reports', name: 'interview-reports', component: () => import('./views/InterviewReportsView.vue'), meta: { title: '我的面经', role: 'STUDENT' } },
    { path: '/workspace/jobs', name: 'jobs', component: () => import('./views/JobsView.vue'), meta: { title: '岗位', role: 'STUDENT' } },
    { path: '/workspace', name: 'workspace', component: () => import('./views/WorkspaceView.vue'), meta: { title: '学生工作台', role: 'STUDENT' } },
    { path: '/workspace/career', name: 'career-direction', component: () => import('./views/CareerDirectionView.vue'), meta: { title: '选择求职方向', role: 'STUDENT' } },
    { path: '/workspace/diagnosis-reports/:directionId', name: 'direction-diagnosis-report', component: () => import('./views/DirectionDiagnosisReportView.vue'), meta: { title: '方向诊断报告', role: 'STUDENT' } },
    { path: '/workspace/learning/:directionId', name: 'learning-route', component: () => import('./views/LearningRouteView.vue'), meta: { title: '方向课程与诊断结果', role: 'STUDENT' } },
    { path: '/workspace/career/plan/:id', name: 'career-plan', component: () => import('./views/CareerResultView.vue'), meta: { title: '简历初评', role: 'STUDENT' } },
    { path: '/workspace/career/interview/:id', name: 'career-interview', component: () => import('./views/CareerResultView.vue'), meta: { title: '简历初评', role: 'STUDENT' } },
    { path: '/workspace/career/skills/:id', name: 'career-skills', component: () => import('./views/SkillSessionView.vue'), meta: { title: '技能核验旁聊', role: 'STUDENT' } },
    { path: '/admin', redirect: { name: 'admin-users' } },
    { path: '/admin/routes', name: 'admin-routes', component: () => import('./views/AdminRoutesView.vue'), meta: { title: '方向与路线', role: 'ADMIN' } },
    { path: '/admin/jobs', name: 'admin-jobs', component: () => import('./views/AdminJobsView.vue'), meta: { title: '岗位管理', role: 'ADMIN' } },
    { path: '/admin/users', name: 'admin-users', component: () => import('./views/AdminUsersView.vue'), meta: { title: '用户管理中心', role: 'ADMIN' } },
    { path: '/:pathMatch(.*)*', redirect: { name: 'login' } },
  ],
})

router.beforeEach(async (to) => {
  await restoreSession()
  if (!to.meta.role) {
    return account.value ? accountHome() : true
  }
  if (!account.value) return { name: 'login' }
  return account.value.role === to.meta.role ? true : accountHome()
})

router.afterEach((to) => {
  document.title = `${to.meta.title ?? '循职'} · Fieldward`
})
