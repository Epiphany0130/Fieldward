/** Guard workspace requests against account changes, unmounts and superseded loads. */
export function createWorkspaceOwnerGuard(currentOwner) {
  let epoch = 0
  let load = 0
  return {
    invalidate() { epoch++; load++ },
    begin() { return { owner: currentOwner(), epoch } },
    guardChild(callback) {
      const owner = currentOwner(), born = epoch
      return (...args) => { if (owner != null && owner === currentOwner() && born === epoch) callback(...args) }
    },
    beginLoad() { return { owner: currentOwner(), epoch, load: ++load } },
    current(token) {
      return token.owner != null && token.owner === currentOwner() && token.epoch === epoch &&
        (token.load === undefined || token.load === load)
    },
  }
}
