export function createCareerRequestGuard(currentOwner: () => string | null | undefined): {
  invalidate(): void
  begin(): { owner: string | null | undefined; epoch: number; load?: number }
  beginLoad(): { owner: string | null | undefined; epoch: number; load?: number }
  current(token: { owner: string | null | undefined; epoch: number; load?: number }): boolean
}
