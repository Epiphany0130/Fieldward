export function scanForOwner<T>(items: T[], owner: string, currentOwner: () => string | undefined, run: (item: T, owner: string) => Promise<void>): Promise<void>
