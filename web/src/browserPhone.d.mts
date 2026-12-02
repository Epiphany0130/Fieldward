export function browserPhone(events: {
  fixtureOnly?: boolean
  allowFixtureVideo?: boolean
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
  submitFixture(answer: string): void
  startTurn(): void
  endTurn(): void
  completeDiagnosis(): void
  readonly socket?: WebSocket
}

export function sampleLighting(stream: MediaStream, signal: AbortSignal): Promise<{lighting:string;framing:string}>
export function makePcmCapture(stream: MediaStream, emit:(chunk:Uint8Array)=>void, signal:AbortSignal):Promise<{stop():void}>
