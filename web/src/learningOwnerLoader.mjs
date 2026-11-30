/** Discard responses from earlier account loads, including a switch away and back. */
export function createOwnerLoader(state, fetchData) {
  let generation = 0
  return async (owner, direction) => {
    const current = ++generation
    state.owner = owner
    state.snapshot = undefined
    state.challenges = []
    state.error = ''
    if (!owner) return
    try {
      const [snapshot, challenges] = await fetchData(owner, direction)
      if (current === generation) { state.snapshot = snapshot; state.challenges = challenges }
    } catch (error) {
      if (current === generation) state.error = error
    }
  }
}
