export function createResumeDraftOwner(currentOwner: () => string | null | undefined): {
  invalidate(): void
  load<T>(request: () => Promise<T>, onLoaded: (result: T) => void, onError: (error: unknown) => unknown | Promise<unknown>, onFinally: () => void): Promise<void>
  write<S, T>(options: {save?: () => Promise<S>; onSaved: (result: S) => void; submit?: () => Promise<T>; onSubmitted: (result: T) => unknown | Promise<unknown>; onError: (error: unknown) => unknown | Promise<unknown>; onFinally: () => void}): Promise<void>
}
