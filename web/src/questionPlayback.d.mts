export function questionPlayback(options: {
  engine?: SpeechSynthesis
  utterance: (text: string) => SpeechSynthesisUtterance
  player: HTMLAudioElement
  load: (question: string, signal: AbortSignal) => Promise<Blob>
  status: (message: string) => void
}): { speak(text: string): Promise<void>; stop(): void }
