import { api, ApiError } from './api'

interface Evidence { id: number; outcome: string; sourceType: string }
interface Capability { capabilityId: string; title: string; objective: string; evidence: Evidence[]; currentOutcome: string }
interface DiagnosisReport {
  summary: string
  findings: { capabilityId: string; outcome: string; highlight: string }[]
  pending: string[]
  routeTasks: string[]
  presentation: string
}
export interface RouteSnapshot { accountId: string; directionId: string; directionTitle: string; capabilities: Capability[]; diagnosis: DiagnosisReport | null }

export async function readDirectionRoute(owner: string, direction: string): Promise<RouteSnapshot> {
  const snapshot = await api<RouteSnapshot>(`/career/directions/${encodeURIComponent(direction)}/route`)
  if (snapshot.accountId !== owner || snapshot.directionId !== direction)
    throw new ApiError(403, '登录账号或求职方向已变更，请刷新页面。')
  return snapshot
}
