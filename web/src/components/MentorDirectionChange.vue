<script setup lang="ts">
import {computed, ref, watch} from 'vue'
import {api, ApiError, errorMessage} from '../api'
import {account} from '../session'
import type {DirectionChangeAction} from '../mentor'

const props = defineProps<{owner: string; action: DirectionChangeAction}>()
const emit = defineEmits<{confirmed: []; expired: []}>()
const localStatus = ref<DirectionChangeAction['status']>()
const status = computed(() => localStatus.value ?? props.action.status)
const busy = ref(false)
const message = ref('')
watch(() => props.action.status, () => { localStatus.value = undefined })
async function decide(decision: 'confirm' | 'cancel') {
  const owner = props.owner
  const id = props.action.id
  if (account.value?.id !== owner || busy.value || status.value !== 'PENDING') return
  busy.value = true
  message.value = ''
  try {
    await api(`/career/direction-changes/${id}/${decision}`, 'POST', {accountId:owner})
    if (account.value?.id !== owner || props.action.id !== id) return
    localStatus.value = decision === 'confirm' ? 'CONFIRMED' : 'CANCELLED'
    if (decision === 'confirm') emit('confirmed')
  } catch (error) {
    if (account.value?.id !== owner || props.action.id !== id) return
    if (error instanceof ApiError && error.status === 401) emit('expired')
    else {
      if (error instanceof ApiError && [404,409].includes(error.status)) localStatus.value = 'STALE'
      message.value = errorMessage(error)
    }
  } finally { busy.value = false }
}
</script>

<template>
  <div class="direction-change-action">
    <template v-if="status === 'PENDING'">
      <button class="button button-primary" type="button" :disabled="busy" @click="decide('confirm')">确认切换</button>
      <button class="button button-quiet" type="button" :disabled="busy" @click="decide('cancel')">取消</button>
    </template>
    <p v-else role="status">{{ status === 'CONFIRMED' ? '已确认切换。' : status === 'CANCELLED' ? '已取消这次方向切换。' : '这次比较已过期，请重新提出切换。' }}</p>
    <p v-if="message" role="alert">{{ message }}</p>
  </div>
</template>

<style scoped>
.direction-change-action { display:flex; gap:.6rem; flex-wrap:wrap; align-items:center; margin-top:.6rem; }
.direction-change-action button { min-height:44px; }
</style>
