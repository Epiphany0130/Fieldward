import { createWorkspaceOwnerGuard } from './workspaceOwnerGuard.mjs'

/** Keep each stage of loading, saving and submitting tied to its initiating account. */
export function createResumeDraftOwner(currentOwner) {
  const guard = createWorkspaceOwnerGuard(currentOwner)
  return {
    invalidate: () => guard.invalidate(),
    async load(request, onLoaded, onError, onFinally) {
      const token = guard.beginLoad()
      try { const result = await request(); if (guard.current(token)) onLoaded(result) }
      catch (error) { if (guard.current(token)) await onError(error) }
      finally { if (guard.current(token)) onFinally() }
    },
    async write({save, onSaved, submit, onSubmitted, onError, onFinally}) {
      const token = guard.begin()
      try {
        if (save) { const result = await save(); if (!guard.current(token)) return; onSaved(result) }
        if (submit) { const result = await submit(); if (!guard.current(token)) return; await onSubmitted(result) }
      } catch (error) { if (guard.current(token)) await onError(error) }
      finally { if (guard.current(token)) onFinally() }
    },
  }
}
