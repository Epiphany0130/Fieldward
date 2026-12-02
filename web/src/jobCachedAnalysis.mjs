/** Merge background results only for current snapshots; never reuse an outdated local result. */
export function mergeCachedAnalyses(previous, oldKeys, entries, snapshotKey, newerPost = () => false) {
  const merged = { ...previous }
  for (const entry of entries) {
    const id = entry.job.id
    const sameSnapshot = oldKeys.get(id) === snapshotKey(entry)
    const preserve = sameSnapshot && newerPost(id)
    if (!preserve) delete merged[id]
    if (!preserve && entry.personalAnalysis) merged[id] = entry.personalAnalysis
  }
  return merged
}

export function jobMatchCaption(status, analysis) {
  if (status === 'DIAGNOSIS_REQUIRED') return '完成首次诊断后查看能力证据覆盖率。'
  if (analysis?.percent != null) return `AI 识别要求的证据覆盖率估算：${analysis.percent}%`
  const reasons = {
    PROCESSING: '正在分析岗位要求。',
    FAILED: '岗位分析暂时失败。',
    UNVERIFIED: '岗位要求尚待核验。',
    READY: '岗位缺少可核验的能力要求。',
    ESTIMATE: '目前的证据不足以计算覆盖率。',
  }
  return `岗位匹配待核验 · ${analysis?.reason || reasons[status] || '岗位要求正在等待分析。'}`
}
