<script setup lang="ts">
import { ref, watch } from 'vue'
import { watchCallCredits, type CallCreditSnapshot, type CallStage } from '../callCredits.mjs'

const props = defineProps<{ owner: string; stage: CallStage }>()
const credit = ref<CallCreditSnapshot | null>()
watch(() => [props.owner, props.stage] as const, ([owner, stage], _, onCleanup) => {
  credit.value = undefined
  onCleanup(watchCallCredits(owner, stage, snapshot => { credit.value = snapshot }))
}, { immediate: true, flush: 'sync' })
</script>

<template>
  <template v-if="credit">
    <p>账户余额 {{ credit.balance }} 积分，可用于本阶段新预留的有 {{ credit.available }} 积分。</p>
    <p v-if="credit.low && stage==='LEARNING'" role="alert">生成新练习需要 {{ credit.nextCost }} 积分，当前可用积分不足。已有讲解可免费复习。</p>
    <p v-else-if="credit.low" role="alert">本次通话可以继续完成。再次开始{{ { DIAGNOSIS: '诊断', INTERVIEW: '面试', LEARNING: '讲练' }[stage] }}需要 {{ credit.nextCost }} 积分，当前可用积分不足。</p>
  </template>
  <p v-else-if="credit === null">暂时无法读取通话可用积分。</p>
</template>
