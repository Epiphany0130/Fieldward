export function jobEvidenceRows({ matched, pending, missing }) {
  return [
    ...matched.map(evidence => ({ requirement: evidence.requirement, label: '有通过证据', evidence })),
    ...pending.map(requirement => ({ requirement, label: '待验证' })),
    ...missing.map(requirement => ({ requirement, label: '需要练习' })),
  ]
}
