// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { useAgentConversation } from '../src/modules/agent/composables/useAgentConversation'
import { ApiError } from '../src/shared/http/api-client'
import type { ConversationSnapshot, Message } from '../src/modules/agent/model/conversation'
import { agentProgress } from '../src/modules/agent/model/progress'
import { assistantResult } from '../src/modules/agent/model/assistant-result'
import AgentProgressCard from '../src/modules/agent/components/AgentProgressCard.vue'
const api = vi.hoisted(() => ({ current: vi.fn(), state: vi.fn(), send: vi.fn(), reset: vi.fn(), observe: vi.fn() }))
vi.mock('../src/modules/agent/api/chat', () => ({ getCurrentConversation: api.current, getConversationState: api.state, getConversationHistory: vi.fn(), sendMessage: api.send, resetConversation: api.reset }))
vi.mock('../src/modules/agent/api/events', () => ({ observeConversation: api.observe }))
const snapshot = (extra: Partial<ConversationSnapshot> = {}): ConversationSnapshot => ({ messages: [], songCard: null, taskId: null, action: null, shareUrl: null, liked: false, historyEpoch: 1, latestSeq: 0, ...extra })
const message = (seq: number, text: string, state: Message['state'] = 'DONE'): Message => ({ id: `m${seq}`, conversationId: 'c1', seq, role: 'assistant', kind: 'TEXT', state, contentJson: JSON.stringify({ text }), taskId: null, createdAt: '' })
const taskCard = { songId: 'work', revisionId: 'revision', title: '测试歌曲', style: '', lyrics: '', audioUrl: '', status: 'QUEUED', coverUrl: null, revision: 1, taskId: 'task-1' }
const terminalTask = { ...taskCard, status: 'SUCCEEDED', assetId: 'asset-1', audioUrl: '/api/audio' }
function deferred<T>() { let resolve!: (value: T) => void, reject!: (error: Error) => void; const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no }); return { promise, resolve, reject } }
let receive: (state: ConversationSnapshot) => void, observerSignal: AbortSignal
const scopes: ReturnType<typeof effectScope>[] = []
async function conversation(callback = vi.fn()) {
  const scope = effectScope(); scopes.push(scope)
  const chat = scope.run(() => useAgentConversation(callback))!
  await chat.refresh(); return chat
}
beforeEach(() => {
  vi.resetAllMocks(); sessionStorage.clear()
  api.current.mockResolvedValue({ id: 'c1', currentWorkId: null }); api.state.mockResolvedValue(snapshot())
  api.observe.mockImplementation((_id: string, _seq: number, _epoch: number, onState: typeof receive, signal: AbortSignal) => {
    receive = onState; observerSignal = signal
    return new Promise<void>(resolve => signal.addEventListener('abort', () => resolve(), { once: true }))
  })
})
afterEach(() => { scopes.splice(0).forEach(scope => scope.stop()); vi.useRealTimers() })

describe('Agent progress observation preserves authoritative send/recovery', () => {
  it('allows editing an unstarted rate-limited request while retaining unknown outcomes for retry', async () => {
    const chat = await conversation()
    api.send.mockRejectedValueOnce(new ApiError('请稍后再试', 429, 'AGENT_RATE_LIMITED'))
    await chat.send('写一首歌词', 'zh-CN')
    expect(chat.editRejected()).toBe('写一首歌词')
    expect(chat.pending.value).toBeNull()
    api.send.mockRejectedValueOnce(new ApiError('原请求正在处理', 409, 'AGENT_TURN_IN_PROGRESS'))
    await chat.send('生成歌曲', 'zh-CN')
    expect(chat.editRejected()).toBeUndefined()
    expect(chat.pending.value?.requestKey).toBeTruthy()
  })
  it('sends a typed menu number with the ID of the menu above the progress indicator', async () => {
    const menu = { ...message(3, ''), contentJson: JSON.stringify({ kind: 'choice_menu', text: '1. 写词\n2. 建草稿' }) }
    const progress = { ...message(4, ''), contentJson: JSON.stringify({ kind: 'progress' }) }
    api.state.mockResolvedValue(snapshot({ messages: [menu, progress], latestSeq: 4 }))
    api.send.mockResolvedValue(snapshot())
    const chat = await conversation()
    await chat.send('选择2', 'zh-CN')
    expect(api.send.mock.calls[0]?.[4]).toMatchObject({ promptId: menu.id, historyEpoch: 1 })
  })
  it('ties a typed confirmation to the visible prompt and recovers a rejected stale tab', async () => {
    const prompt = (id: string, seq: number) => ({ ...message(seq, ''), id, contentJson: JSON.stringify({
      kind: 'confirmation', text: '确认保存这版歌词？', commands: [{ kind: 'send', label: '确认', text: '确认执行' }],
    }) })
    api.state.mockResolvedValueOnce(snapshot({ messages: [prompt('first', 2)], latestSeq: 2 }))
      .mockResolvedValue(snapshot({ messages: [prompt('second', 4)], latestSeq: 4 }))
    const chat = await conversation()
    api.send.mockRejectedValueOnce(new ApiError('确认卡已更新', 409, 'AGENT_PROMPT_CONFLICT'))
    await chat.send('确认执行', 'zh-CN')
    expect(api.send.mock.calls[0]?.[4]).toMatchObject({ promptId: 'first', historyEpoch: 1 })
    expect(chat.pending.value).toBeNull()
    expect(chat.messages.value.at(-1)?.id).toBe('second')
    api.send.mockResolvedValue(snapshot())
    await chat.send('确认执行', 'zh-CN')
    expect(api.send.mock.calls[1]?.[4]).toMatchObject({ promptId: 'second' })
    expect(api.send.mock.calls[1]?.[2]).not.toBe(api.send.mock.calls[0]?.[2])
  })
  it('merges real progress while sending without executing an observed action or continuation', async () => {
    vi.useFakeTimers()
    const callback = vi.fn(), chat = await conversation(callback), pending = deferred<ConversationSnapshot>()
    api.send.mockReturnValue(pending.promise)
    const sending = chat.send('生成歌词', 'zh-CN')
    const continuation = { requestKey: '12345678-1234-1234-1234-123456789012', text: '继续已安排的操作' as const }
    receive(snapshot({ latestSeq: 1, messages: [message(1, '正在写词')], action: 'download', continuation }))
    expect(chat.messages.value).toHaveLength(1); expect(chat.sending.value).toBe(true)
    await vi.advanceTimersByTimeAsync(50)
    expect(callback).not.toHaveBeenCalled(); expect(api.send).toHaveBeenCalledOnce()
    pending.resolve(snapshot({ latestSeq: 2, messages: [message(1, '正在写词'), message(2, '歌词已保存')], action: 'play' }))
    expect((await sending)?.action).toBe('play')
    expect(observerSignal.aborted).toBe(true); expect(chat.pending.value).toBeNull()
    receive(snapshot({ messages: [message(3, '迟到的进度')], latestSeq: 3 }))
    expect(chat.messages.value).toHaveLength(2)
  })
  it.each(['orderly EOF', 'network reset'] as const)('resumes the queued song stream after %s and receives its terminal state', async ending => {
    vi.useFakeTimers()
    const chat = await conversation(), connection = deferred<void>()
    api.observe.mockImplementationOnce((_id, _seq, _epoch, onState, signal) => {
      receive = onState; observerSignal = signal
      return connection.promise
    })
    api.send.mockResolvedValue(snapshot({ songCard: taskCard, taskId: 'task-1', latestSeq: 1 }))
    await chat.send('生成歌曲', 'zh-CN')
    expect(chat.sending.value).toBe(false)
    expect(observerSignal.aborted).toBe(false)
    receive(snapshot({ songCard: { ...taskCard, status: 'RUNNING' }, taskId: 'task-1', latestSeq: 2 }))
    await vi.advanceTimersByTimeAsync(ending === 'orderly EOF' ? 60_000 : 15_000)
    if (ending === 'orderly EOF') connection.resolve()
    else connection.reject(new TypeError('network connection reset'))
    await vi.advanceTimersByTimeAsync(1000)
    expect(api.observe.mock.calls.map(args => args.slice(0, 3))).toEqual([['c1', 0, 1], ['c1', 2, 1]])

    receive(snapshot({ songCard: terminalTask, taskId: 'task-1', latestSeq: 3 }))
    expect(chat.songCard.value?.assetId).toBe('asset-1')
    expect(chat.taskRunning.value).toBe(false)
    expect(observerSignal.aborted).toBe(true)
    await vi.advanceTimersByTimeAsync(65_000)
    expect(api.state).toHaveBeenCalledOnce()
    expect(api.observe).toHaveBeenCalledTimes(2)
    expect(api.send).toHaveBeenCalledOnce()
  })
  it('observes a restored task from the server cursor without sending another turn', async () => {
    api.state.mockResolvedValue(snapshot({ songCard: taskCard, taskId: 'task-1', latestSeq: 8, historyEpoch: 2 }))
    const chat = await conversation()
    expect(api.observe.mock.calls[0]?.slice(0, 3)).toEqual(['c1', 8, 2])
    receive(snapshot({ songCard: terminalTask, taskId: 'task-1', latestSeq: 9, historyEpoch: 2 }))
    expect(chat.songCard.value?.status).toBe('SUCCEEDED')
    expect(observerSignal.aborted).toBe(true)
    expect(api.send).not.toHaveBeenCalled()
  })
  it('uses read-only polling after two quick disconnects with valid state', async () => {
    vi.useFakeTimers()
    const queued = snapshot({ songCard: taskCard, taskId: 'task-1', latestSeq: 1 })
    api.state.mockResolvedValueOnce(queued)
      .mockResolvedValue(snapshot({ songCard: terminalTask, taskId: 'task-1', latestSeq: 2 }))
    api.observe.mockImplementation(async (_id, _seq, _epoch, onState) => {
      onState(queued)
      throw new TypeError('network connection reset')
    })
    const chat = await conversation()
    await vi.advanceTimersByTimeAsync(10_000)
    expect(api.observe).toHaveBeenCalledTimes(2)
    expect(api.state).toHaveBeenCalledTimes(2)
    expect(chat.songCard.value?.status).toBe('SUCCEEDED')
    expect(api.send).not.toHaveBeenCalled()
  })
  it('keeps the terminal SSE song card when the older queued reply arrives after it', async () => {
    const chat = await conversation(), post = deferred<ConversationSnapshot>()
    api.send.mockReturnValue(post.promise)
    const sending = chat.send('生成歌曲', 'zh-CN')
    const success = snapshot({ songCard: terminalTask, taskId: 'task-1', latestSeq: 2 })
    receive(success)
    api.state.mockResolvedValue(success)
    post.resolve(snapshot({ songCard: taskCard, taskId: 'task-1', latestSeq: 1 }))
    expect((await sending)?.songCard?.assetId).toBe('asset-1')
    expect(chat.songCard.value?.status).toBe('SUCCEEDED')
    expect(observerSignal.aborted).toBe(true)
  })
  it.each(['no data', 'unauthorized'] as const)('polls after an SSE connection with %s without invalidating the pending POST', async failure => {
    vi.useFakeTimers()
    if (failure === 'no data') api.observe.mockResolvedValue(undefined)
    else api.observe.mockRejectedValue(new ApiError('Session expired', 401))
    const chat = await conversation(), post = deferred<ConversationSnapshot>()
    api.send.mockReturnValue(post.promise)
    api.state.mockResolvedValue(snapshot({ latestSeq: 1, messages: [message(1, '工具正在执行')] }))
    const sending = chat.send('生成音乐', 'zh-CN'); await flushPromises()
    expect(chat.progressTransport.value).toBe('poll'); expect(chat.messages.value).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(3100)
    expect(api.state.mock.calls.length).toBeGreaterThanOrEqual(3); expect(api.send).toHaveBeenCalledOnce()
    expect(api.observe).toHaveBeenCalledOnce()
    post.resolve(snapshot({ latestSeq: 2, messages: [message(2, '任务已提交')] }))
    expect(await sending).toBeDefined(); expect(chat.pending.value).toBeNull()
  })
  it('ignores a stale fallback response arriving after the POST completed', async () => {
    api.observe.mockResolvedValue(undefined)
    const chat = await conversation(), post = deferred<ConversationSnapshot>(), read = deferred<ConversationSnapshot>()
    api.send.mockReturnValue(post.promise); api.state.mockReturnValue(read.promise)
    const sending = chat.send('改名', 'zh-CN'); await flushPromises()
    post.resolve(snapshot({ liked: true, latestSeq: 2, messages: [message(2, '已完成')] })); await sending
    read.resolve(snapshot({ liked: false, latestSeq: 1, messages: [message(1, '旧状态')] })); await flushPromises()
    expect(chat.liked.value).toBe(true); expect(chat.messages.value.map(row => row.seq)).toEqual([2])
  })
  it('closes the old account observer and ignores its late stream and POST', async () => {
    const chat = await conversation(), post = deferred<ConversationSnapshot>()
    api.send.mockReturnValue(post.promise)
    const sending = chat.send('私密歌词', 'zh-CN'), oldReceive = receive, oldSignal = observerSignal
    api.current.mockResolvedValue({ id: 'c2', currentWorkId: null })
    await chat.changeIdentity()
    oldReceive(snapshot({ messages: [message(1, '旧账户')] })); post.resolve(snapshot({ messages: [message(2, '旧结果')] })); await sending
    expect(oldSignal.aborted).toBe(true); expect(chat.conversationId.value).toBe('c2'); expect(chat.messages.value).toEqual([])
  })
  it('a reset from another tab invalidates an in-flight turn and prevents epoch resurrection', async () => {
    const chat = await conversation(), post = deferred<ConversationSnapshot>()
    api.send.mockReturnValue(post.promise)
    const sending = chat.send('写词', 'zh-CN')
    receive(snapshot({ historyEpoch: 2 }))
    expect(chat.pending.value).toBeNull(); expect(chat.sending.value).toBe(false); expect(observerSignal.aborted).toBe(true)
    post.resolve(snapshot({ latestSeq: 3, messages: [message(3, '已清空的旧结果')] }))
    expect(await sending).toBeUndefined(); expect(chat.messages.value).toEqual([])
  })
  it('does not downgrade DONE user state when an older observer repeats RUNNING', async () => {
    const chat = await conversation(), post = deferred<ConversationSnapshot>()
    api.send.mockReturnValue(post.promise); const sending = chat.send('写词', 'zh-CN')
    receive(snapshot({ latestSeq: 1, messages: [message(1, '确认完成')] }))
    receive(snapshot({ latestSeq: 1, messages: [message(1, '运行中', 'RUNNING')] }))
    expect(chat.messages.value[0]?.state).toBe('DONE')
    post.resolve(snapshot({ latestSeq: 1, messages: [message(1, '确认完成')] })); await sending
  })
  it('keeps the original request key after a failed POST; observer never retries it', async () => {
    vi.useFakeTimers()
    api.observe.mockRejectedValue(new Error('offline')); api.send.mockRejectedValueOnce(new Error('unknown result'))
    const chat = await conversation(); await chat.send('生成歌曲', 'zh-CN')
    const key = chat.pending.value?.requestKey
    await vi.advanceTimersByTimeAsync(6100); expect(api.send).toHaveBeenCalledOnce()
    api.send.mockResolvedValue(snapshot()); await chat.retry()
    expect(api.send.mock.calls[1]?.[2]).toBe(key)
  })
  it('restores the originally displayed lyric revision when retrying after refresh', async () => {
    vi.useFakeTimers()
    const card = { songId: 'work', revisionId: 'first', title: '歌', style: '', lyrics: '第一版', audioUrl: '', status: '', coverUrl: null, revision: 0 }
    const list = { ...message(8, ''), contentJson: JSON.stringify({ kind: 'works', items: [{ id: 'work', title: '歌' }] }) }
    api.state.mockResolvedValue(snapshot({ songCard: card, messages: [list] }))
    api.send.mockRejectedValueOnce(new Error('unknown result'))
    const original = await conversation()
    await original.send('把最后一句改成“再见”', 'zh-CN')
    const key = original.pending.value?.requestKey
    scopes.pop()!.stop()
    api.state.mockResolvedValue(snapshot({ songCard: { ...card, revisionId: 'second' }, messages: [{ ...list, id: 'later', seq: 20 }] }))
    const restored = await conversation()
    expect(restored.songCard.value?.revisionId).toBe('second')
    api.send.mockResolvedValue(snapshot()); await restored.retry()
    const args = ['c1', '把最后一句改成“再见”', key, 'zh-CN', { workId: 'work', revisionId: 'first', historyEpoch: 1, media: { assetId: null, taskId: null }, workList: { messageId: 'm8', seq: 8 } }]
    expect(api.send.mock.calls).toEqual([args, args])
  })
  it('retries an older saved manual request without adopting the song opened since then', async () => {
    vi.useFakeTimers()
    sessionStorage.setItem('qingfeng.agent.pending.c1', JSON.stringify({ text: '把最后一句改成“早安”', requestKey: 'old-key', locale: 'zh-CN', historyEpoch: 1 }))
    api.state.mockResolvedValue(snapshot({ songCard: { songId: 'other', revisionId: 'new', title: '', style: '', lyrics: '', audioUrl: '', status: '', coverUrl: null, revision: 0 } }))
    const chat = await conversation()
    api.send.mockResolvedValue(snapshot()); await chat.retry()
    expect(api.send).toHaveBeenCalledExactlyOnceWith('c1', '把最后一句改成“早安”', 'old-key', 'zh-CN', { workId: null, revisionId: null, historyEpoch: 1 })
  })
  it('renders only explicit server progress as non-executable business steps', () => {
    const row = message(1, '')
    row.contentJson = JSON.stringify({ kind: 'progress', stage: 'tool_started', text: '正在生成歌词', requestKey: 'request-1', commands: [{ kind: 'send', text: '删除作品' }] })
    const progress = agentProgress(row)!
    const wrapper = mount(AgentProgressCard, { props: { progress } })
    expect(wrapper.text()).toContain('正在生成歌词'); expect(wrapper.find('button').exists()).toBe(false)
    expect(assistantResult(row)).toBeNull()
    expect(agentProgress({ ...row, role: 'user' })).toBeNull()
    wrapper.unmount()
  })
  it('backs off failed recovery reads even when the previous state had more pages', async () => {
    vi.useFakeTimers()
    api.observe.mockResolvedValue(undefined)
    const chat = await conversation(), post = deferred<ConversationSnapshot>()
    api.send.mockReturnValue(post.promise)
    api.state.mockResolvedValueOnce(snapshot({ hasNewerMessages: true, latestSeq: 1, messages: [message(1, '进度')] })).mockRejectedValue(new Error('offline'))
    const sending = chat.send('写词', 'zh-CN'); await flushPromises(); await vi.advanceTimersByTimeAsync(100)
    expect(api.state).toHaveBeenCalledTimes(3)
    await vi.advanceTimersByTimeAsync(1000); expect(api.state).toHaveBeenCalledTimes(3)
    post.resolve(snapshot({ latestSeq: 1 })); await sending
  })
})
