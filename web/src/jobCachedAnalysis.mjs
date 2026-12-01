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
