export function isHintDirty(key, drafts, baseline) {
  return (drafts[key] ?? '') !== (baseline[key] ?? '')
}

export function syncHintDrafts(hints, drafts, baseline) {
  const nextBaseline = Object.fromEntries(hints.map(hint => [`${hint.jobId}:${hint.field}`, hint.userValue]))
  const nextDrafts = { ...nextBaseline }
  for (const key of Object.keys(drafts)) {
    if (isHintDirty(key, drafts, baseline)) nextDrafts[key] = drafts[key]
  }
  return { drafts: nextDrafts, baseline: nextBaseline }
}
