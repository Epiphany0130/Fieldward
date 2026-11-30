type LoadToken = { owner: string | undefined, generation: number }
type MutationToken = { owner: string | undefined, epoch: number, finished: boolean }
export function createJobLoadGuard(currentOwner: () => string | undefined): { begin(): LoadToken, invalidate(): void, current(token: LoadToken): boolean, beginMutation(): MutationToken, mutationCurrent(token: MutationToken): boolean, finishMutation(token: MutationToken): boolean }
