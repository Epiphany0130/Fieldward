export function localDiagnosisPort(dev: boolean, protocol: string, hostname: string, value?: string): number | undefined
export function browserDiagnosis(options: {
  port: number
  fixtureOnly?: boolean
  getAccount: () => string | undefined
  onQuestion?: (question?: string) => void
  onCompleted?: () => void
  onInvalidated: () => void
  onState: (text: string, connected: boolean) => void
}): {
  start(directionId: string, mode?: 'PHONE' | 'VIDEO', resumeSessionId?: string): Promise<void>
  stop(): void
  dispose(): void
  revalidate(): Promise<void>
  startTurn(): void
  endTurn(): void
  submitFixture(answer: string): void
  complete(): void
}
