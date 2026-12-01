type Resume = { version: number }
type Direction = { id: string; title: string }
type Job = { job: { title: string }; match: { jobVersion: number } }
export type InterviewSelection = { resumeVersion: number | undefined; kind: 'job' | 'direction'; jobVersion: number | undefined; directionId: string; unavailable: boolean }
export function initialInterviewSelection(query: Record<string, unknown>, resumes: Resume[], directions: Direction[], jobs: Job[], currentDirection: string | null | undefined): InterviewSelection
export function canStartInterview(selection: InterviewSelection, transportReady: boolean): boolean

export function watchInterviewTarget(source: () => unknown[], reload: () => void): () => void
