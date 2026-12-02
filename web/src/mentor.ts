import { ApiError, requestApi } from './api'

export interface DirectionChangeAction {
  id: string
  status: 'PENDING' | 'CONFIRMED' | 'CANCELLED' | 'STALE'
}

export interface MentorTurn {
  directionChange?: DirectionChangeAction | null
  id: string
  requestId: string
  studentMessage: string | null
  mentorReply: string | null
  status: 'STREAMING' | 'COMPLETED' | 'INTERRUPTED'
  createdAt: string
  sources: MentorSource[]
}

export interface MentorSource {
  id: string
  label: string
  href: string | null
  excerpt: string
}

export interface SideChat {
  capabilityId?: string | null
  id: string
  title: string
  verificationId: string | null
}

export interface MemoryResume {
  version: number
  submittedAt: string
  fileName: string | null
  readable: boolean
  ocrStatus: 'PENDING' | 'PROCESSING' | 'RETRY' | 'READY' | 'EMPTY' | 'FAILED' | null
}

export interface MemoryFile {
  id: string
  name: string
  createdAt: string
  readable: boolean
  ocrStatus: MemoryResume['ocrStatus']
}

export interface MemoryPage<T> {
  items: T[]
  nextBefore: string | null
}

export interface MentorMaterials {
  accountId: string
  resumes: MemoryPage<MemoryResume>
  files: MemoryPage<MemoryFile>
}

export interface MentorHistory {
  accountId: string
  available: boolean
  turns: MentorTurn[]
  nextBefore: string | null
  active: MentorTurn | null
  watched: MentorTurn | null
}

export interface StudentMessage {
  requestId: string
  content: string
}

type MentorEvent =
  | { name: 'turn' | 'done' | 'interrupted'; turn: MentorTurn }
  | { name: 'delta'; text: string }
  | { name: 'notice'; text: string; forgetProposal?: string; historyChanged?: boolean; chooseScope?: boolean }

function readEvent(frame: string): MentorEvent | null {
  let name = ''
  const data: string[] = []
  for (const line of frame.split(/\r?\n/)) {
    if (line.startsWith('event:')) name = line.slice(6).trim()
    if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
  }
  if (!data.length) return null
  if (name === 'delta') return { name, text: JSON.parse(data.join('\n')).text }
  if (name === 'notice') {
    const notice = JSON.parse(data.join('\n'))
    return { name, text: notice.text, forgetProposal: notice.forgetProposal, historyChanged: notice.historyChanged === true, chooseScope: notice.chooseScope === true }
  }
  if (name === 'turn' || name === 'done' || name === 'interrupted') {
    return { name, turn: JSON.parse(data.join('\n')) }
  }
  return null
}

export async function streamMentor(accountId: string, sideId: string | null, message: StudentMessage, signal: AbortSignal,
                                   receive: (event: MentorEvent) => void) {
  const path = sideId ? `/mentor/turns?side=${encodeURIComponent(sideId)}` : '/mentor/turns'
  const response = await requestApi(path, 'POST', { accountId, ...message },
    'text/event-stream, application/problem+json', signal)
  if (!response.body || !response.headers.get('Content-Type')?.includes('text/event-stream')) {
    throw new ApiError(0, '未能连接 Mentor，请稍后重试。')
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  try {
    for (;;) {
      const { done, value } = await reader.read()
      buffer += done ? decoder.decode() : decoder.decode(value, { stream: true })
      for (let separator = /\r?\n\r?\n/.exec(buffer); separator; separator = /\r?\n\r?\n/.exec(buffer)) {
        const event = readEvent(buffer.slice(0, separator.index))
        buffer = buffer.slice(separator.index + separator[0].length)
        if (!event) continue
        receive(event)
        if (event.name === 'done' || event.name === 'interrupted' || event.name === 'notice') return
      }
      if (done || buffer.length > 96000) {
        throw new ApiError(0, '连接已中断，可以重试这条消息。')
      }
    }
  } finally {
    await reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}
