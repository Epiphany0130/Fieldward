export function createResumeUploadOwner(currentOwner: () => string | null | undefined): {
  invalidate(): void
  submit<T>(request: () => Promise<T>, onSuccess: (value: T) => unknown | Promise<unknown>,
            onError: (error: unknown) => unknown | Promise<unknown>, onFinally?: () => void): Promise<void>
}
