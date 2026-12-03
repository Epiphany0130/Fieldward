<script setup lang="ts">
import { ref } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { errorMessage } from './api'
import { confirmDiscardDraft } from './resumeDraft'
import { account, signOut } from './session'
import './style.css'

const router = useRouter()
const route = useRoute()
const signingOut = ref(false)
const signOutError = ref('')

async function logout() {
  if (!confirmDiscardDraft()) return
  signingOut.value = true
  signOutError.value = ''
  try {
    await signOut()
    await router.replace({ name: 'login' })
  } catch (error) {
    signOutError.value = errorMessage(error)
  } finally {
    signingOut.value = false
  }
}
</script>

<template>
  <div class="app" :class="{ 'public-home': route.name === 'home' }">
    <a class="skip-link" href="#main">跳到主要内容</a>
    <header class="topbar">
      <div class="topbar-inner">
        <RouterLink class="brand" to="/" aria-label="循职 Fieldward 首页">
          <span class="brand-mark" aria-hidden="true"></span>
          <span class="brand-name">循职 <span>Fieldward</span></span>
        </RouterLink>
        <nav v-if="account?.role === 'STUDENT'" class="product-nav" aria-label="学生导航">
          <RouterLink :to="{name:'workspace'}">工作台</RouterLink>
          <RouterLink :to="{name:'resume-draft'}">我的简历</RouterLink>
          <RouterLink :to="{name:'interview-setup'}">模拟面试</RouterLink>
          <RouterLink :to="{name:'jobs'}">岗位市场</RouterLink>
        </nav>
        <nav v-if="route.name === 'home'" class="product-nav public-nav" aria-label="产品导航">
          <a href="#preview">工作台预览</a><a href="#journey">使用流程</a>
        </nav>
        <RouterLink v-if="route.name === 'home'" class="nav-login" :to="{name:'login'}">登录 <span aria-hidden="true">↗</span></RouterLink>
        <div v-if="account" class="account-nav">
          <span class="account-name">{{ account.displayName }}</span>
          <button class="button button-quiet" type="button" :disabled="signingOut" @click="logout">
            {{ signingOut ? '正在退出…' : '退出登录' }}
          </button>
        </div>
      </div>
    </header>
    <p v-if="signOutError" class="notice notice-error app-notice" role="alert">{{ signOutError }}</p>
    <RouterView v-slot="{ Component, route }">
      <component :is="Component" v-if="Component" :key="String(route.name) + ':' + (account?.id ?? 'signed-out')" />
      <main v-else id="main" tabindex="-1" class="page"><p role="status">正在加载…</p></main>
    </RouterView>
  </div>
</template>
