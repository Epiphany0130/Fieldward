export function createJobLoadGuard(currentOwner) {
  let generation = 0
  let epoch = 0
  let mutations = 0
  return {
    begin() { return { owner: currentOwner(), generation: ++generation } },
    invalidate() { generation++; epoch++; mutations = 0 },
    current(token) { return token.owner != null && currentOwner() === token.owner && generation === token.generation && mutations === 0 },
    beginMutation() { generation++; mutations++; return { owner: currentOwner(), epoch, finished: false } },
    mutationCurrent(token) { return !token.finished && token.owner != null && currentOwner() === token.owner && token.epoch === epoch },
    finishMutation(token) {
      if (token.finished) return false
      token.finished = true
      if (token.epoch !== epoch || token.owner == null || currentOwner() !== token.owner) return false
      mutations--; generation++
      return mutations === 0
    },
  }
}
