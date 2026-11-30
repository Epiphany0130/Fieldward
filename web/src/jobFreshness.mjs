export function jobFreshnessLabel(verifiedAt, needsVerification) {
  const seen = new Date(verifiedAt).toLocaleString('zh-CN')
  return `来源最近收录时间：${seen}${needsVerification ? ' · 待核验，最近未能确认该岗位仍在来源中' : ''}`
}
