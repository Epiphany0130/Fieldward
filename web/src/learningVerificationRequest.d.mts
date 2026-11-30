export function finishVerification<T>(storage: Pick<Storage, 'getItem' | 'removeItem'>, key: string, requestId: string, submit: () => Promise<T>): Promise<T>
