export interface CallCreditSnapshot { balance: number; available: number; nextCost: number; low: boolean }
export type CallStage = 'DIAGNOSIS' | 'INTERVIEW' | 'LEARNING'
export function watchCallCredits(accountId: string, stage: CallStage,
  update: (snapshot: CallCreditSnapshot | null) => void): () => void
