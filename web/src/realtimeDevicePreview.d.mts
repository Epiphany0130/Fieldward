export function createDevicePreview(options: {
  request: (constraints: MediaStreamConstraints) => Promise<MediaStream>
  state: (value: { busy: boolean; status: string }) => void
  preview: (stream: MediaStream | null) => void
}): {
  check(mode: 'PHONE' | 'VIDEO'): Promise<void>
  stop(status?: string): void
  dispose(): void
}
