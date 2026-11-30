export function challengeLabel(c) {
  if (c.jobVersionId != null) return `岗位要求「${c.requirementTitle}」：${c.requirementText}`
  if (c.assessmentId != null) return `职业报告原文「${c.reportExcerpt}」`
  if (c.diagnosisSessionId != null) return `诊断报告原文「${c.reportExcerpt}」`
  return '能力证据'
}
export function reassessmentLabel(relation, outcome) {
  if (relation === 'UNCERTAIN') return 'AI 不能确定原判断与核验结果的关系，原判断仍待核实。'
  const result = outcome === 'PASSED' ? '通过' : '需要继续练习'
  if (relation === 'CONFLICTS') return `AI 估计认为原判断与核验题涉及同一具体内容，两者存在冲突：新核验${result}。请以这次核验范围内的新证据重新看待该判断，其他部分仍待核实。`
  if (relation === 'ALIGNS') return `AI 估计认为原判断与核验题涉及同一具体内容，两者一致：新核验${result}。其他部分仍待核实。`
  return '原判断仍待核实。'
}
export function reportReassessments(items, assessmentId) {
  return items.filter(item => item.assessmentId === assessmentId && item.reassessmentRelation != null)
}
export function jobReassessments(items, version) {
  return items.filter(item => item.jobVersionId === version && item.reassessmentRelation != null)
}
export function diagnosisReassessments(items, session) {
  return items.filter(item => item.diagnosisSessionId === session && item.reassessmentRelation != null)
}

export function orderedReassessments(items, allItems = items) {
  const seen = new Set()
  const byId = new Map(allItems.map(item => [item.id, item]))
  function rootId(item) {
    const visited = new Set()
    while (item.parentChallengeId != null && !visited.has(item.id)) {
      visited.add(item.id)
      const parent = byId.get(item.parentChallengeId)
      if (!parent) return item.parentChallengeId
      item = parent
    }
    return item.id
  }
  return [...items].sort((a, b) => (Date.parse(b.reassessedAt) || 0) - (Date.parse(a.reassessedAt) || 0) || b.id - a.id).map(item => {
    const key = rootId(item)
    const latest = !seen.has(key)
    seen.add(key)
    return { ...item, latest }
  })
}
export function reassessmentTime(value) {
  return value ? new Date(value).toLocaleString('zh-CN') : '时间未知'
}
