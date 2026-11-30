export function sourceDetails(sourceId, requirements) {
  const lines = sourceId.startsWith('lever-') ? requirements.split('\n\n', 1)[0].split('\n') : []
  const values = prefix => lines.filter(line => line.startsWith(prefix)).map(line => line.slice(prefix.length).trim()).filter(Boolean)
  return {
    locations: values('Location: ').join('、') || values('country: ').join('、') || '来源未提供，请核对原始职位',
    compensation: values('Compensation: ').join('；') || '来源未提供结构化薪酬，请核对原始职位'
  }
}
