type Token = { owner: string | null | undefined; epoch: number; load?: number }
export function createWorkspaceOwnerGuard(currentOwner: () => string | null | undefined): {
  invalidate(): void
  guardChild(callback: () => void): () => void
  begin(): Token
  beginLoad(): Token
  current(token: Token): boolean
}
