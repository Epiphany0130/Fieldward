import { createWorkspaceOwnerGuard } from './workspaceOwnerGuard.mjs'

/** Keep report reads and side-chat actions scoped to the initiating session. */
export function createInterviewOwnerState(currentOwner, callbacks) {
  const guard = createWorkspaceOwnerGuard(currentOwner)
  let opening = false
  return {
    reset() { guard.invalidate(); opening = false; callbacks.reset?.() },
    async load(request) {
      const token = guard.beginLoad()
      if (!guard.current(token)) return
      callbacks.loading?.(true)
      try {
        const reports = await request(token.owner)
        if (guard.current(token)) callbacks.loaded?.(reports)
      } catch (error) {
        if (guard.current(token)) callbacks.failed?.(error)
      } finally {
        if (guard.current(token)) callbacks.loading?.(false)
      }
    },
    async open(request) {
      if (opening) return
      const token = guard.begin()
      if (!guard.current(token)) return
      opening = true
      callbacks.busy?.(true)
      try {
        const side = await request(token.owner)
        if (guard.current(token)) await callbacks.opened?.(side)
      } catch (error) {
        if (guard.current(token)) callbacks.failed?.(error)
      } finally {
        if (guard.current(token)) { opening = false; callbacks.busy?.(false) }
      }
    },
  }
}
