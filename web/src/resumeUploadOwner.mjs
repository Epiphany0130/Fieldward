import { createWorkspaceOwnerGuard } from './workspaceOwnerGuard.mjs'

/** Discard upload completions after account changes or view disposal. */
export function createResumeUploadOwner(currentOwner) {
  const guard = createWorkspaceOwnerGuard(currentOwner)
  return {
    invalidate: () => guard.invalidate(),
    async submit(request, onSuccess, onError, onFinally = () => {}) {
      const token = guard.begin()
      try {
        const result = await request()
        if (guard.current(token)) await onSuccess(result)
      } catch (error) {
        if (guard.current(token)) await onError(error)
      } finally {
        if (guard.current(token)) onFinally()
      }
    },
  }
}
