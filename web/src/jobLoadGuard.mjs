export function createJobLoadGuard(currentOwner) {
  let generation = 0
  return {
    begin() { return { owner: currentOwner(), generation: ++generation } },
    invalidate() { generation++ },
    current(token) { return token.owner != null && currentOwner() === token.owner && generation === token.generation },
  }
}
