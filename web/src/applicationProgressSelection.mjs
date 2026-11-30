export async function submitProgressSelection(select, savedStatus, save) {
  const requestedStatus = select.value
  select.value = savedStatus ?? ''
  if (requestedStatus) await save(requestedStatus)
}
