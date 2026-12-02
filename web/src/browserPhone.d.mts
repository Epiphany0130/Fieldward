export function browserPhone(events: {
  readyTimeoutMs?: number
  previewVideo?(stream: MediaStream | null): void
  onPlaybackError(): void
  onStatus(text: string): void
  onQuestion?(text: string): void
  onTurnComplete?(question: string): void
  onCompleted?(): void
  reportLabels?: { uncertain: string; completed: string; generating: string }
}): {
  connectReady(connection: { port: number; account: number; session: string; grant: string; mode?: string }): Promise<void>
  stop(): void
  startTurn(): void
  endTurn(): void
  completeDiagnosis(): void
  readonly socket?: WebSocket
}
