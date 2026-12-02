interface Evidence<R> {
  requirement: R
  evidenceId: number
  sourceType: string
  sourceId: string
}

export function jobEvidenceRows<R>(result: {
  matched: Evidence<R>[]
  pending: R[]
  missing: R[]
}): { requirement: R; label: string; evidence?: Evidence<R> }[]
