export function localDiagnosisPort(dev: boolean, protocol: string, hostname: string, value?: string): number | undefined
export function browserDiagnosis(options: {
  port: number
  getAccount: () => string | undefined
  onCompleted?: () => void
  onInvalidated: () => void
  onState: (text: string, connected: boolean) => void
}): {
  start(directionId: string): Promise<void>
  stop(): void
  dispose(): void
  revalidate(): Promise<void>
  startTurn(): void
  endTurn(): void
  complete(): void
}
