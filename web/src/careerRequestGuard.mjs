import { createWorkspaceOwnerGuard } from './workspaceOwnerGuard.mjs'

/** Invalidate outstanding career-page operations when the account changes. */
export function createCareerRequestGuard(currentOwner) {
  return createWorkspaceOwnerGuard(currentOwner)
}
