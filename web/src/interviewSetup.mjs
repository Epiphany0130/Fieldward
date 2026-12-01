import { watch } from 'vue'

export function watchInterviewTarget(source, reload) {
  return watch(source, reload, { flush: 'sync' })
}

export function initialInterviewSelection(query, resumes, directions, jobs, currentDirection) {
  const resumeVersion=resumes.length ? Math.max(...resumes.map(item => item.version)) : undefined
  if (typeof query.jobVersion === 'string') {
    const parsed = Number(query.jobVersion)
    const available = Number.isSafeInteger(parsed) && parsed > 0 && jobs.some(item => item.match.jobVersion === parsed)
    return { resumeVersion, kind:'job', jobVersion:available ? parsed : undefined, directionId:'', unavailable:!available }
  }
  const preferred=typeof query.directionId === 'string' ? query.directionId : currentDirection
  const directionId=directions.some(item => item.id === preferred) ? preferred : ''
  return { resumeVersion, kind:'direction', jobVersion:undefined, directionId, unavailable:false }
}
export function canStartInterview(selection, transportReady) {
  return !!transportReady && Number.isSafeInteger(selection.resumeVersion) && selection.resumeVersion > 0 &&
    (selection.kind === 'job' ? Number.isSafeInteger(selection.jobVersion) && selection.jobVersion > 0 : !!selection.directionId)
}
