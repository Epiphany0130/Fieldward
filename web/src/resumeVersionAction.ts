export async function performVersionAction<B, R>(
  sourceVersion: number,
  loadBaseline: () => Promise<B>,
  confirmAction: (baseline: B, sourceVersion: number) => boolean,
  perform: (sourceVersion: number, baseline: B) => Promise<R> | R,
  isCurrent: () => boolean = () => true,
): Promise<R | undefined> {
  const baseline = await loadBaseline()
  if (!isCurrent()) return undefined
  if (!confirmAction(baseline, sourceVersion)) return undefined
  if (!isCurrent()) return undefined
  return perform(sourceVersion, baseline)
}
