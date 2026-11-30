export function challengeLabel(c: {jobVersionId: number | null, requirementTitle: string | null, requirementText: string | null, assessmentId: number | null, diagnosisSessionId: string | null, reportExcerpt: string | null}): string
export function reassessmentLabel(relation: string, outcome: string | null): string
export function reportReassessments<T extends {assessmentId: number | null, reassessmentRelation: string | null}>(items: T[], assessmentId: number): T[]
export function jobReassessments<T extends {jobVersionId: number | null, reassessmentRelation: string | null}>(items: T[], version: number): T[]
export function diagnosisReassessments<T extends {diagnosisSessionId: string | null, reassessmentRelation: string | null}>(items: T[], session: string): T[]

export function orderedReassessments<T extends {id: number, reassessedAt: string | null}>(items: T[], allItems?: T[]): (T & {latest: boolean})[]
export function reassessmentTime(value: string | null): string
