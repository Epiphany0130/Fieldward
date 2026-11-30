/** Stop a batch as soon as its originating account is no longer active. */
export async function scanForOwner(items, owner, currentOwner, run) {
  for (const item of items) {
    if (currentOwner() !== owner) return
    await run(item, owner)
    if (currentOwner() !== owner) return
  }
}
