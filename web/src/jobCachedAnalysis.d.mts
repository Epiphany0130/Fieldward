export function mergeCachedAnalyses<A, E extends { job: { id: number }, personalAnalysis?: A | null }>(previous: Record<number, A>, oldKeys: Map<number, string>, entries: E[], snapshotKey: (entry: E) => string, newerPost?: (jobId: number) => boolean): Record<number, A>
export function jobMatchCaption(status: string, analysis?: { percent: number | null; reason?: string | null } | null): string
