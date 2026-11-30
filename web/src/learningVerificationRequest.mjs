// Keep the idempotency key if grading fails or its response is lost.
export async function finishVerification(storage, key, requestId, submit) {
  const result = await submit()
  if (storage.getItem(key) === requestId) storage.removeItem(key)
  return result
}
