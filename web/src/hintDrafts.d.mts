export function isHintDirty(key: string, drafts: Record<string, string>, baseline: Record<string, string>): boolean
export function syncHintDrafts(hints: { jobId: number; field: string; userValue: string }[], drafts: Record<string, string>, baseline: Record<string, string>): { drafts: Record<string, string>; baseline: Record<string, string> }
