import { computed, onScopeDispose, ref } from 'vue'
import { getConversationState, getConversationHistory, getCurrentConversation, resetConversation, sendMessage } from '../api/chat'
import { observeConversation } from '../api/events'
import { ApiError } from '../../../shared/http/api-client'
import { latestAssistantTurn, displayedWorkList } from '../model/assistant-result'
import { isAgentContinuation, type AgentContinuation, type ConversationSnapshot, type DisplayedContext, type Message, type SongCard } from '../model/conversation'

interface PendingTurn { text: string; requestKey: string; locale: string; displayedContext?: DisplayedContext; rejected?: boolean; historyEpoch?: number }
export type DeliveredTurn = ConversationSnapshot & { requestKey: string }
const recoveryKey = (id: string) => `qingfeng.agent.pending.${id}`
const activeTaskStatuses = ['QUEUED', 'SUBMITTING', 'RUNNING', 'SAVING', 'SUBMISSION_UNKNOWN']
const terminalTaskStatuses = ['SUCCEEDED', 'FAILED', 'CANCELLED', 'CANCELED']

/** Only unacknowledged requests are kept locally, so retry reuses the original idempotency key. */
export function useAgentConversation(onContinuation?: (snapshot: DeliveredTurn) => void) {
  const conversationId = ref(''), messages = ref<Message[]>([]), songCard = ref<SongCard | null>(null)
  const taskId = ref<string | null>(null), shareUrl = ref<string | null>(null), liked = ref(false)
  const loading = ref(false), sending = ref(false), error = ref(''), refreshError = ref('')
  const pending = ref<PendingTurn | null>(null)
  const hasOlderMessages = ref(false), loadingOlder = ref(false), historyError = ref('')
  let historyEpoch: number | undefined, latestSeq = 0, historyRequest = 0, hasNewerMessages = false
  const continuation = ref<AgentContinuation | null>(null)
  const autoStarted = new Set<string>()
  const taskRunning = computed(() => !!taskId.value && activeTaskStatuses.includes(songCard.value?.status ?? ''))
  const canObserveTask = () => taskRunning.value && (!pending.value || pending.value.rejected === true)
  let disposed = false, timer: ReturnType<typeof setTimeout> | undefined, refreshVersion = 0, pollRequest = 0
  let observation: AbortController | undefined, observationTimer: ReturnType<typeof setTimeout> | undefined
  const progressTransport = ref<'stream' | 'poll' | null>(null)

  function remember() {
    try {
      if (pending.value) sessionStorage.setItem(recoveryKey(conversationId.value), JSON.stringify(pending.value))
      else sessionStorage.removeItem(recoveryKey(conversationId.value))
    } catch { /* In-memory retry still uses the original key when storage is unavailable. */ }
  }
  function restore() {
    pending.value = null
    try {
      const value = JSON.parse(sessionStorage.getItem(recoveryKey(conversationId.value)) || 'null') as PendingTurn | null
      if (value && typeof value.text === 'string' && typeof value.requestKey === 'string' && typeof value.locale === 'string') {
        // Old manual requests lack a displayed version. A retry must not adopt the current tab's new selection.
        if (!value.displayedContext && !isAgentContinuation(value)) value.displayedContext = { workId: null, revisionId: null }
        if (value.displayedContext && value.historyEpoch !== undefined) value.displayedContext.historyEpoch ??= value.historyEpoch
        pending.value = value
      }
    } catch { /* Ignore a corrupt local hint; authoritative history still loads. */ }
  }
  function merge(rows: Message[]) {
    const byId = new Map(messages.value.map(message => [message.id, message]))
    for (const message of rows) {
      const existing = byId.get(message.id)
      // A delayed observer must not turn an acknowledged message back into RUNNING.
      if (existing && ['DONE', 'FAILED'].includes(existing.state) && ['PENDING', 'RUNNING'].includes(message.state)) continue
      byId.set(message.id, message)
    }
    messages.value = [...byId.values()].sort((a, b) => a.seq - b.seq)
  }
  function apply(snapshot: ConversationSnapshot, observeOnly = false) {
    if (snapshot.historyEpoch !== undefined && historyEpoch !== undefined && snapshot.historyEpoch < historyEpoch) return false
    const changed = snapshot.historyEpoch !== undefined && historyEpoch !== undefined && snapshot.historyEpoch !== historyEpoch
    if (changed) { messages.value = []; historyRequest++; loadingOlder.value = false; continuation.value = null; autoStarted.clear() }
    if (snapshot.historyEpoch === undefined || historyEpoch === undefined || changed) messages.value = [...snapshot.messages].sort((a, b) => a.seq - b.seq)
    else merge(snapshot.messages)
    if (snapshot.historyEpoch !== undefined) {
      historyEpoch = snapshot.historyEpoch
      if (pending.value?.historyEpoch !== undefined && pending.value.historyEpoch !== historyEpoch) { pending.value = null; remember() }
    }
    latestSeq = changed ? snapshot.latestSeq ?? 0 : Math.max(latestSeq, snapshot.latestSeq ?? messages.value.at(-1)?.seq ?? 0)
    hasNewerMessages = snapshot.hasNewerMessages === true
    if (snapshot.messagesMode !== 'append' || changed) hasOlderMessages.value = snapshot.hasOlderMessages ?? false
    const staleTask = !changed && !!snapshot.taskId && snapshot.taskId === taskId.value
      && terminalTaskStatuses.includes(songCard.value?.status ?? '') && activeTaskStatuses.includes(snapshot.songCard?.status ?? '')
    if (!staleTask) {
      songCard.value = snapshot.songCard
      taskId.value = snapshot.taskId
    }
    shareUrl.value = snapshot.shareUrl
    liked.value = snapshot.liked
    // Only normal recovery or the POST response may arrange the next authorized turn.
    if (!observeOnly) continuation.value = isAgentContinuation(snapshot.continuation) ? snapshot.continuation : null
    return staleTask
  }
  function stopObservation() {
    observation?.abort(); observation = undefined
    clearTimeout(observationTimer); progressTransport.value = null
  }
  function startObservation(version: number) {
    stopObservation()
    const id = conversationId.value, controller = new AbortController()
    observation = controller
    const active = () => !disposed && !controller.signal.aborted && version === refreshVersion && id === conversationId.value
      && (sending.value || canObserveTask())
    const receive = (snapshot: ConversationSnapshot, viaPoll = false) => {
      if (!active()) return false
      const epoch = historyEpoch
      if (!sending.value && epoch !== undefined && snapshot.historyEpoch === epoch && (snapshot.latestSeq ?? latestSeq) < latestSeq) return false
      apply(snapshot, !viaPoll || sending.value || !!pending.value); refreshError.value = ''
      if (epoch !== undefined && historyEpoch !== epoch) {
        // Another tab reset the conversation. Neither this POST nor its observer may revive it.
        refreshVersion++; sending.value = false; stopObservation(); schedulePoll()
      } else if (!sending.value && !taskRunning.value) {
        stopObservation()
        // Recover any previously authorized continuation through the normal state read.
        if (!viaPoll && !pending.value && isAgentContinuation(snapshot.continuation)) void poll(true)
        else schedulePoll()
      }
      return true
    }
    const fallback = async () => {
      if (!active()) return
      progressTransport.value = 'poll'
      let succeeded = false
      try {
        const snapshot = await getConversationState(id, latestSeq, historyEpoch)
        succeeded = receive(snapshot, true)
      } catch (cause) {
        if (active()) refreshError.value = cause instanceof Error ? cause.message : '暂时无法刷新进度，正在重试。'
      } finally {
        if (active()) observationTimer = setTimeout(() => { void fallback() }, succeeded && hasNewerMessages ? 0 : 3000)
      }
    }
    // Established streams can end or lose their connection. Limit retries after quick disconnects.
    let quickCloses = 0
    const open = async () => {
      if (!active()) return
      progressTransport.value = 'stream'
      const started = Date.now()
      let received = false
      try {
        await observeConversation(id, latestSeq, historyEpoch, snapshot => {
          received = true
          receive(snapshot)
        }, controller.signal)
      } catch {
        // Use the same recovery decision as EOF, based on whether the stream delivered state.
      }
      if (!active()) return
      quickCloses = Date.now() - started < 10_000 ? quickCloses + 1 : 0
      if (!received || quickCloses > 1) void fallback()
      else observationTimer = setTimeout(() => { void open() }, 1000)
    }
    void open()
  }
  function schedulePoll(readFailed = false) {
    clearTimeout(timer)
    if (!disposed && !sending.value && !loading.value && !pending.value && hasNewerMessages) {
      timer = setTimeout(() => { void poll() }, readFailed ? 3000 : 0)
      return
    }
    if (!disposed && !sending.value && !loading.value && !pending.value && continuation.value && !autoStarted.has(continuation.value.requestKey)) {
      timer = setTimeout(() => {
        if (disposed || sending.value || loading.value || pending.value || !continuation.value) return
        const next = continuation.value
        if (autoStarted.has(next.requestKey)) return
        autoStarted.add(next.requestKey)
        pending.value = { text: next.text, requestKey: next.requestKey, locale: 'zh-CN', historyEpoch }; remember()
        void deliver().then(result => { if (result) onContinuation?.(result) })
      }, 0)
      return
    }
    if (disposed || observation || sending.value) return
    if (canObserveTask()) startObservation(refreshVersion)
    else if (pending.value && !pending.value.rejected) timer = setTimeout(() => { void poll() }, 3000)
  }
  async function poll(recoverTerminal = false) {
    const version = refreshVersion, request = ++pollRequest
    let failed = false
    try {
      const snapshot = await getConversationState(conversationId.value, latestSeq, historyEpoch)
      if (disposed || version !== refreshVersion || request !== pollRequest) return
      apply(snapshot, !!pending.value); refreshError.value = ''
    } catch (cause) {
      failed = true
      if (!disposed && version === refreshVersion && request === pollRequest) refreshError.value = cause instanceof Error ? cause.message : '暂时无法刷新进度，正在重试。'
    } finally {
      if (!disposed && version === refreshVersion && request === pollRequest) {
        if (failed && recoverTerminal) timer = setTimeout(() => { void poll(true) }, 3000)
        else schedulePoll(failed)
      }
    }
  }
  async function loadOlder() {
    if (!conversationId.value || !hasOlderMessages.value || loadingOlder.value || !messages.value.length) return
    const id = conversationId.value, epoch = historyEpoch, request = ++historyRequest
    loadingOlder.value = true; historyError.value = ''
    try {
      const page = await getConversationHistory(id, messages.value[0]!.seq)
      if (disposed || request !== historyRequest || id !== conversationId.value || epoch !== historyEpoch) return
      if (page.historyEpoch !== historyEpoch) { await refresh(); return }
      merge(page.messages); hasOlderMessages.value = page.hasOlderMessages
    } catch (cause) { if (!disposed && request === historyRequest) historyError.value = cause instanceof Error ? cause.message : '历史消息加载失败，请重试。' }
    finally { if (!disposed && request === historyRequest) loadingOlder.value = false }
  }
  async function refresh() {
    if (loading.value || sending.value) return
    loading.value = true; error.value = ''
    const version = ++refreshVersion
    stopObservation()
    try {
      const conversation = await getCurrentConversation()
      if (disposed || version !== refreshVersion) return
      conversationId.value = conversation.id
      restore()
      const snapshot = await getConversationState(conversation.id)
      if (disposed || version !== refreshVersion) return
      apply(snapshot); refreshError.value = ''
    } catch (cause) {
      if (!disposed && version === refreshVersion) error.value = cause instanceof Error ? cause.message : '会话加载失败，请重试。'
    } finally {
      if (!disposed && version === refreshVersion) { loading.value = false; schedulePoll() }
    }
  }
  async function deliver(): Promise<DeliveredTurn | undefined> {
    if (!pending.value || sending.value || !conversationId.value) return
    sending.value = true; error.value = ''; const version = ++refreshVersion; clearTimeout(timer)
    const turn = pending.value
    continuation.value = null
    startObservation(version)
    let recheckTerminal = false
    try {
      const snapshot = await sendMessage(conversationId.value, turn.text, turn.requestKey, turn.locale, turn.displayedContext)
      if (disposed || version !== refreshVersion) return
      recheckTerminal = apply(snapshot); pending.value = null; remember(); refreshError.value = ''
      return { ...snapshot, songCard: recheckTerminal ? songCard.value : snapshot.songCard, requestKey: turn.requestKey }
    } catch (cause) {
      if (!disposed && version === refreshVersion) {
        error.value = cause instanceof Error ? cause.message : '发送未确认，请重试原请求。'
        if (cause instanceof ApiError && ['REQUEST_KEY_CONFLICT', 'AGENT_PROMPT_CONFLICT', 'AGENT_HISTORY_CONFLICT', 'AGENT_REQUEST_ABANDONED', 'AGENT_PLAN_STALE'].includes(cause.code ?? '')) {
          pending.value = null
          remember()
          await poll()
          return
        }
        // A definitive rejection can be edited. Ambiguous delivery must retain its original key.
        if (cause instanceof ApiError && (cause.status === 400 || ['AGENT_BUSY', 'AGENT_RATE_LIMITED', 'AGENT_TOKEN_BUDGET_EXCEEDED'].includes(cause.code ?? '')) && pending.value) {
          pending.value.rejected = true; remember()
        }
      }
    } finally {
      if (!disposed && version === refreshVersion) {
        sending.value = false
        if (!canObserveTask()) stopObservation()
        if (recheckTerminal) void poll(true)
        else schedulePoll()
      }
    }
  }
  function editRejected(): string | undefined {
    if (sending.value || !pending.value?.rejected) return
    const text = pending.value.text
    pending.value = null; remember(); error.value = ''
    return text
  }
  async function reset(): Promise<boolean> {
    if (!conversationId.value || sending.value || loading.value) return false
    loading.value = true; const version = ++refreshVersion; clearTimeout(timer); stopObservation()
    try {
      await resetConversation(conversationId.value)
      if (disposed || version !== refreshVersion) return false
      pending.value = null; remember(); continuation.value = null; autoStarted.clear(); messages.value = []; songCard.value = null
      historyRequest++; historyEpoch = undefined; latestSeq = 0; hasNewerMessages = false; hasOlderMessages.value = false; loadingOlder.value = false; historyError.value = ''
      taskId.value = null; shareUrl.value = null; liked.value = false; error.value = ''; refreshError.value = ''
      return true
    } catch (cause) {
      if (!disposed && version === refreshVersion) error.value = cause instanceof Error ? cause.message : '清空会话失败，请重试。'
      return false
    } finally { if (!disposed && version === refreshVersion) { loading.value = false; schedulePoll() } }
  }
  /** A reply started under a different identity must never repopulate the new account's screen. */
  async function changeIdentity() {
    refreshVersion++; clearTimeout(timer); stopObservation(); continuation.value = null; autoStarted.clear()
    historyRequest++; historyEpoch = undefined; latestSeq = 0; hasNewerMessages = false; hasOlderMessages.value = false; loadingOlder.value = false; historyError.value = ''
    conversationId.value = ''; messages.value = []; songCard.value = null; taskId.value = null
    shareUrl.value = null; liked.value = false; pending.value = null; error.value = ''; refreshError.value = ''
    loading.value = false; sending.value = false
    await refresh()
  }
  async function send(text: string, locale: string, onQueued?: () => void, creationAction?: DisplayedContext['creationAction'], creationChoice?: string): Promise<DeliveredTurn | undefined> {
    if (!text.trim() || sending.value || loading.value || pending.value) return
    const displayedContext: DisplayedContext = { workId: songCard.value?.songId ?? null, revisionId: songCard.value?.revisionId ?? null }
    if (creationAction) {
      displayedContext.creationAction = creationAction
      if (creationChoice) displayedContext.creationChoice = creationChoice
    }
    const card = songCard.value
    if (card) displayedContext.media = { assetId: card.assetId ?? null, taskId: card.taskId ?? null }
    const lastTurn = latestAssistantTurn(messages.value)
    const numbered = /^(?:选|选择|第)?[1-9][0-9]?(?:项|个)?$|^#choice:/.test(text.trim())
    if (lastTurn && (numbered || ['confirmation', 'waiting'].includes(lastTurn.kind))) displayedContext.promptId = lastTurn.id
    const list = displayedWorkList(messages.value)
    if (list) displayedContext.workList = list
    if (!conversationId.value) { await refresh(); if (!conversationId.value || error.value || pending.value) return }
    if (historyEpoch !== undefined) displayedContext.historyEpoch = historyEpoch
    const typedApproval = !creationAction && lastTurn?.approval && /^(?:确认执行|确认生成|确认开始|确认|yes|confirm|go ahead)[。！! ]*$/i.test(text.trim())
    const message = typedApproval ? '#approve:' + lastTurn!.approval : text.trim()
    const approval = /^#approve:([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/i.exec(message)?.[1]
    pending.value = { text: message, locale, requestKey: approval ?? crypto.randomUUID(), historyEpoch, displayedContext }
    remember()
    onQueued?.()
    return deliver()
  }
  onScopeDispose(() => { disposed = true; refreshVersion++; clearTimeout(timer); stopObservation() })
  return { conversationId, messages, songCard, taskId, shareUrl, liked, taskRunning, loading, sending, error, refreshError, pending, progressTransport, hasOlderMessages, loadingOlder, historyError, loadOlder, refresh, send, retry: deliver, editRejected, reset, changeIdentity }
}
