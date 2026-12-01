type Callbacks<R, S> = {
  reset?: () => void
  loading?: (value: boolean) => void
  loaded?: (reports: R) => void
  failed?: (error: unknown) => void
  busy?: (value: boolean) => void
  opened?: (side: S) => void | Promise<void>
}
export function createInterviewOwnerState<R, S>(owner: () => string | null | undefined, callbacks: Callbacks<R, S>): {
  reset(): void
  load(request: (owner: string) => Promise<R>): Promise<void>
  open(request: (owner: string) => Promise<S>): Promise<void>
}
