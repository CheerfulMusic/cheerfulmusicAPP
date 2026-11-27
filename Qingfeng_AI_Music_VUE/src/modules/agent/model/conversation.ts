/** 对话式 Agent 会话的前端同构契约，与后端 agent/api 下 4 个 record 一一对应。W1 冻结。 */
export type MessageRole = 'user' | 'assistant'
export type MessageKind = 'TEXT' | 'TOOL_CARD' | 'PLACEHOLDER'
/** state 枚举固定为这四种；W2 的 busy 排队写 PLACEHOLDER + PENDING。 */
export type MessageState = 'PENDING' | 'RUNNING' | 'DONE' | 'FAILED'
export type ToolResultStatus = 'ok' | 'busy' | 'error' | 'clarify'

export type CreationAction = 'POLISH_LYRICS' | 'GENERATE_SONG' | 'PREVIEW_MV'
export interface DisplayedContext {
  creationAction?: CreationAction
  creationChoice?: string
  workId: string | null
  revisionId: string | null
  workList?: { messageId: string; seq: number }
  historyEpoch?: number
  promptId?: string
  media?: { assetId: string | null; taskId: string | null }
}

export interface SongCard {
  songId: string | null
  title: string
  style: string
  lyrics: string
  audioUrl: string
  status: string
  coverUrl: string | null
  revision: number
  revisionId?: string | null
  audioOrigin?: 'IMPORTED' | 'GENERATED' | null
  assetId?: string | null
  taskId?: string | null
}

export interface AgentContinuation { requestKey: string; text: '继续已安排的操作' }
export function isAgentContinuation(value: unknown): value is AgentContinuation {
  if (!value || typeof value !== 'object') return false
  const candidate = value as Record<string, unknown>
  return candidate.text === '继续已安排的操作' && typeof candidate.requestKey === 'string'
    && /^[\da-f]{8}-[\da-f]{4}-[\da-f]{4}-[\da-f]{4}-[\da-f]{12}$/i.test(candidate.requestKey)
}

export interface ConversationSnapshot {
  messagesMode?: 'replace' | 'append'
  hasOlderMessages?: boolean
  hasNewerMessages?: boolean
  oldestSeq?: number
  latestSeq?: number
  historyEpoch?: number
  continuation?: AgentContinuation | null
  messages: Message[]
  songCard: SongCard | null
  taskId: string | null
  action: string | null
  shareUrl: string | null
  liked: boolean
}

export interface ConversationHistory {
  messages: Message[]
  hasOlderMessages: boolean
  oldestSeq: number
  latestSeq: number
  historyEpoch: number
}

export function displayTurnText(text: string): string {
  const command = /^#command:[\da-f-]{36}:\d+:\d+ (.{1,200})$/i.exec(text)
  if (command) return command[1]!
  if (/^(?:查看|列出|显示)作品\s+[\da-f-]{36}\s+的音频(?:列表)?[。！!]*$/i.test(text)) return '查看作品的音频版本'
  if (/^#approve:[0-9a-f-]{36}$/.test(text)) return '确认执行'
  return /^#choice:[0-9a-f-]{36}:([1-9])$/.exec(text)?.[1] ?? text
}

/** Never display tool payload JSON as a reply. */
export function messageText(message: Message): string {
  try {
    const body = JSON.parse(message.contentJson || '{}') as Record<string, unknown>
    if (typeof body.text === 'string') return message.role === 'user' ? displayTurnText(body.text) : body.text
    if (typeof body.progress === 'string') return body.progress
  } catch { /* A malformed older message must not break the rest of the conversation. */ }
  return message.state === 'FAILED' ? '这一步没有完成，请重新说明你的需求。' : ''
}

export interface Message {
  id: string
  conversationId: string
  seq: number
  role: MessageRole
  kind: MessageKind
  state: MessageState
  contentJson: string | null
  taskId: string | null
  createdAt: string
}

export interface ConversationState {
  conversationId: string
  currentSongJson: string | null
  revision: number
}

export interface ConversationView {
  id: string
  currentWorkId: string | null
}

export interface ToolResult {
  status: ToolResultStatus
  songCard: SongCard | null
  progress: string | null
  errorCode: string | null
  messageId: string
}

const isRecord = (value: unknown): value is Record<string, unknown> =>
  !!value && typeof value === 'object' && !Array.isArray(value)
const isString = (value: unknown): value is string => typeof value === 'string'
const isNullableString = (value: unknown): value is string | null => value === null || isString(value)
const MESSAGE_ROLES: readonly string[] = ['user', 'assistant']
const MESSAGE_KINDS: readonly string[] = ['TEXT', 'TOOL_CARD', 'PLACEHOLDER']
const MESSAGE_STATES: readonly string[] = ['PENDING', 'RUNNING', 'DONE', 'FAILED']
const TOOL_STATUSES: readonly string[] = ['ok', 'busy', 'error', 'clarify']

export function isSongCard(value: unknown): value is SongCard {
  if (!isRecord(value)) return false
  return isNullableString(value.songId)
    && isString(value.title) && isString(value.style) && isString(value.lyrics)
    && isString(value.audioUrl) && isString(value.status)
    && isNullableString(value.coverUrl)
    && typeof value.revision === 'number' && Number.isFinite(value.revision)
}

export function isMessage(value: unknown): value is Message {
  if (!isRecord(value)) return false
  return isString(value.id) && isString(value.conversationId)
    && typeof value.seq === 'number' && Number.isInteger(value.seq)
    && isString(value.role) && MESSAGE_ROLES.includes(value.role)
    && isString(value.kind) && MESSAGE_KINDS.includes(value.kind)
    && isString(value.state) && MESSAGE_STATES.includes(value.state)
    && isNullableString(value.contentJson) && isNullableString(value.taskId)
    && isString(value.createdAt)
}

export function isToolResult(value: unknown): value is ToolResult {
  if (!isRecord(value)) return false
  return isString(value.status) && TOOL_STATUSES.includes(value.status)
    && (value.songCard === null || isSongCard(value.songCard))
    && isNullableString(value.progress) && isNullableString(value.errorCode)
    && isString(value.messageId)
}

/** W1 的离线 stub 契约：后端未启用时前端仍能安全构造一条用户消息。 */
export function stubUserMessage(id: string, conversationId: string, text: string, seq = 1): Message {
  return {
    id, conversationId, seq, role: 'user', kind: 'TEXT', state: 'DONE',
    contentJson: JSON.stringify({ text }), taskId: null,
    createdAt: new Date(0).toISOString(),
  }
}
