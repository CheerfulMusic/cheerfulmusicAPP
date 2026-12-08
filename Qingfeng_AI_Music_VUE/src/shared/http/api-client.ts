import { clearDiagnosticCleanup, clearDiagnosticToken, diagnosticToken } from '../analytics/diagnostic-consent'
import { migrateRecoveryOwner } from '../drafts/recovery'
import { platform } from '../../platform'
import {emptyResponseAllowed,validResponse} from './response-contracts'
import { uploadRequest } from './upload-request'
import { confirmCreation } from '../creation/confirmation'
import { t } from '../i18n'
export class ApiError extends Error { constructor(message: string, public status: number, public code?: string, public retryAfter?: number) { super(message) } }
let csrf = '', sessionPromise: Promise<void> | undefined
let creatorId = '', associatedGuest = ''
export const associatedGuestCreatorId = () => associatedGuest
export const currentCreatorId = () => creatorId
export function lastKnownCreatorId() { try { return sessionStorage.getItem('qingfeng.lastCreator') || '' } catch { return '' } }
export function resetCreatorSession() { clearDiagnosticToken(); clearDiagnosticCleanup(); sessionPromise = undefined; creatorId = ''; associatedGuest = ''; try {sessionStorage.removeItem('qingfeng.lastCreator')} catch {/* 恢复身份不依赖存储。 */} }
type RequestScope = { apiBase: string; csrf?: string }
function endpoint(path: string, base = import.meta.env.VITE_API_BASE_URL || (import.meta.env.MODE === 'native' ? 'https://cheerfulmusic.com/api' : '/api')) {
  if (platform.kind !== 'web' && !base.startsWith('https://')) throw new Error('App需要配置HTTPS API地址')
  return `${base.replace(/\/$/, '')}/${path.replace(/^\//, '')}`
}
// The versioned submit routes also protect newer clients paired with an older server.
function submissionPath(path: string, method: string) {
  const workAction = /^app\/works\/[^/]+\/(?:generations|section-edits|quick-creations(?:\/[^/]+\/retry)?|lyrics\/(?:generate(?:-photo)?|rewrite-line|rewrite-selection|rhyme-line))$/
  return method === 'POST' && (workAction.test(path) || path === 'app/inspiration/rewrite' || path === 'app/music-videos') ? path + '/submit' : path
}
export async function requestJson<T>(path: string, method = 'GET', body?: unknown, timeoutMs = 10000, options?: RequestScope | boolean): Promise<T> {
  const scope = typeof options === 'object' ? options : undefined
  const token = scope ? scope.csrf : csrf
  const payload = body === undefined ? undefined : JSON.stringify(body)
  const send = (signal: AbortSignal, receipt?: string) => fetch(endpoint(scope ? path : submissionPath(path,method), scope?.apiBase), {
    method, credentials: platform.kind === 'web' ? 'same-origin' : 'include', signal,
    headers: { Accept: 'application/json', ...(!scope && diagnosticToken() ? { 'X-QF-Diagnostic-Consent': diagnosticToken() } : {}), ...(options === true ? { Prefer: 'respond-async' } : {}),
      ...(payload === undefined ? {} : { 'Content-Type': 'application/json' }), ...(method !== 'GET' && token ? { 'X-XSRF-TOKEN': token } : {}),
      ...(receipt ? { 'X-Creation-Confirmation': receipt } : {}) }, body: payload,
  })
  try { return await confirmedResponse<T>(path,method,timeoutMs,send,!scope) }
  catch (error) {
    if (error instanceof Error && error.name === 'AbortError') throw new ApiError('请求超时，请检查网络后重试；不要连续重复提交。', 408)
    if (error instanceof TypeError) throw new ApiError('无法连接服务，请检查本地服务和网络连接。', 0)
    throw error
  }
}

const creationItems = {
  MUSIC: ['歌曲生成', 'Music generation'], LYRICS: ['歌词生成', 'Lyrics generation'],
  REWRITE: ['改写', 'Rewrite'], VIDEO: ['音乐视频', 'Music video'], AVATAR: ['头像', 'Avatar'],
} as const

const recoverableRead = /^(?:app\/works(?:\/[\w-]+(?:\/generations|\/quick-creations\/[\w-]+)?)?|public\/discover\/songs\/[\w-]+\/\d+\/lyrics)$/

function pauseBeforeReadRetry(signal: AbortSignal): Promise<void> {
  signal.throwIfAborted()
  return new Promise((resolve, reject) => {
    const abort = () => { clearTimeout(timer); reject(signal.reason) }
    const timer = setTimeout(() => { signal.removeEventListener('abort', abort); resolve() }, 250)
    signal.addEventListener('abort', abort, { once: true })
  })
}

async function confirmedResponse<T>(path: string, method: string, timeoutMs: number,
    send: (signal: AbortSignal, receipt?: string) => Promise<Response>, allowConfirmation = true): Promise<T> {
  async function read(receipt?: string) {
    const controller = new AbortController(), timer = setTimeout(() => controller.abort(), timeoutMs)
    try {
      let response = await send(controller.signal,receipt)
      if (method === 'GET' && recoverableRead.test(path.split('?', 1)[0] ?? '') &&
          (response.status === 502 || response.status === 504) && !response.headers.has('Retry-After')) {
        void response.body?.cancel().catch(() => {})
        await pauseBeforeReadRetry(controller.signal)
        response = await send(controller.signal)
      }
      if (allowConfirmation && !receipt && method === 'POST' && response.status === 428) {
        const data = await response.clone().json().catch(() => null)
        if (data?.code === 'CREATION_QUOTE_REQUIRED') return { kind: 'offer' as const, quote: data.quote }
      }
      return { kind: 'result' as const, value: await decodeResponse<T>(response,path,method) }
    } finally { clearTimeout(timer) }
  }
  const first = await read()
  if (first.kind === 'result') return first.value
  const quote = first.quote
  if (!quote || typeof quote.id !== 'string' || !/^[0-9a-f-]{36}$/i.test(quote.id) ||
      !quote.items || typeof quote.items !== 'object' || Array.isArray(quote.items) ||
      !Number.isSafeInteger(quote.total) || quote.total < 0) throw invalidResponse()
  const entries = Object.entries(quote.items)
  if (!entries.length || entries.some(([item, cost]) => !Object.hasOwn(creationItems, item) ||
      typeof cost !== 'number' || !Number.isSafeInteger(cost) || cost < 0) ||
      entries.reduce((sum, [,cost]) => sum + Number(cost), 0) !== quote.total) throw invalidResponse()
  const en = document.documentElement.lang.toLowerCase().startsWith('en')
  const owner = currentCreatorId()
  const music = entries.some(([item]) => item === 'MUSIC')
  let accepted: boolean
  try { accepted = await confirmCreation({
    kind: music ? 'music' : entries.some(([item]) => item === 'LYRICS') ? 'lyrics' : undefined,
    title: t(music ? '确认生成音乐' : entries.some(([item]) => item === 'LYRICS') ? '确认生成歌词' : '确认创作'),
    message: t(quote.total === 0 ? '本次免费，确认后开始创作。' : '确认后将按以下费用开始创作。'),
    confirmLabel: t(music ? '开始生成音乐' : entries.some(([item]) => item === 'LYRICS') ? '开始生成歌词' : '开始创作'),
    items: entries.map(([item,cost]) => ({ label: creationItems[item as keyof typeof creationItems][en ? 1 : 0], cost: Number(cost) })),
    total: quote.total,
  }) } catch (cause) {
    throw new ApiError(cause instanceof Error ? cause.message : t('创作确认已中断，请返回作品后重新确认。'),409,'CREATION_CONFIRMATION_INTERRUPTED')
  }
  if (!accepted) throw new ApiError(en ? 'Creation cancelled.' : '已取消本次创作。', 428, 'CREATION_CANCELLED')
  if (owner !== currentCreatorId()) throw new ApiError(t('账号已切换，请刷新后继续。'),409,'CREATOR_SESSION_CHANGED')
  const confirmed = await read(quote.id)
  if (confirmed.kind !== 'result') throw invalidResponse()
  return confirmed.value
}
/** Refresh without creating a creator or touching local drafts, including during logout. */
export async function refreshCsrfToken(): Promise<void> {
  csrf = (await requestJson<{ token: string }>('public/csrf')).token
}
export function ensureCreator(): Promise<void> {
  sessionPromise ??= (async () => { await refreshCsrfToken(); const session = await requestJson<{creatorId:string;associatedGuestCreatorId?:string}>('public/session', 'POST', {});
    if(session.associatedGuestCreatorId && !migrateRecoveryOwner(session.associatedGuestCreatorId,session.creatorId))throw new ApiError('本机草稿备份失败，请保留当前编辑，恢复浏览器存储后重试。',0,'LOCAL_DRAFT_MIGRATION_FAILED');
    creatorId = session.creatorId; associatedGuest = session.associatedGuestCreatorId || '';try{sessionStorage.setItem('qingfeng.lastCreator',creatorId)}catch{/* 身份依赖服务器 Cookie，不依赖这个本机恢复提示。 */} })().catch(error => { sessionPromise = undefined; throw error })
  return sessionPromise
}
export const getJson = <T>(path: string) => requestJson<T>(path)
async function decodeResponse<T>(response:Response,path:string,method:string):Promise<T>{
  const raw=await response.text()
  let data:unknown
  try{data=raw.trim()?JSON.parse(raw):undefined}catch{
    if(!response.ok)throw new ApiError(`请求失败（${response.status}），请检查服务状态`,response.status)
    throw invalidResponse()
  }
  if(!response.ok){
    const failure=data&&typeof data==='object'?data as {message?:unknown;code?:unknown}:{}
    const code=typeof failure.code==='string'?failure.code:undefined
    // Listening is public. Counting the play still follows the invitation policy.
    const countingPlay = method === 'POST' && /^public\/discover\/songs\/[^/]+\/\d+\/play$/.test(path)
    if (code === 'INVITE_REQUIRED' && !countingPlay && typeof window !== 'undefined') {
      window.dispatchEvent(new Event('qingfeng:invite-required'))
    }
    throw new ApiError(typeof failure.message==='string'?failure.message:`请求失败（${response.status}），请检查服务状态`,response.status,code,retryAfterSeconds(response.headers.get('Retry-After')))
  }
  if(!raw.trim()&&!emptyResponseAllowed(path,method)||!validResponse(path,method,data,response.status))throw invalidResponse()
  return data as T
}
function invalidResponse(){return new ApiError('服务响应不完整，操作结果尚未确认，请先刷新核对，不要重复提交。',0,'INVALID_RESPONSE')}
export async function uploadForm<T>(path: string, body: FormData, options?: RequestScope | boolean,
    progress?: (percent: number | undefined) => void): Promise<T> {
  const scope = typeof options === 'object' ? options : undefined
  if (!scope) await ensureCreator()
  try{
    return await confirmedResponse<T>(path,'POST',120000, (signal,receipt) => {
      const url = endpoint(scope ? path : submissionPath(path,'POST'), scope?.apiBase)
      const headers = { 'X-XSRF-TOKEN': scope ? scope.csrf ?? '' : csrf,
        ...(!scope && diagnosticToken() ? { 'X-QF-Diagnostic-Consent': diagnosticToken() } : {}),
        ...(options === true ? { Prefer: 'respond-async' } : {}), ...(receipt ? { 'X-Creation-Confirmation': receipt } : {}) }
      return progress ? uploadRequest(url, body, headers, signal, platform.kind !== 'web', progress)
        : fetch(url, { method: 'POST', credentials: platform.kind === 'web' ? 'same-origin' : 'include', body, headers, signal })
    },!scope)
  }catch(error){
    if(error instanceof Error&&['AbortError','TimeoutError'].includes(error.name))throw new ApiError('请求超时，请检查网络后重试；不要连续重复提交。',408)
    if(error instanceof TypeError)throw new ApiError('无法连接服务，请检查本地服务和网络连接。',0)
    throw error
  }
}
export const apiUrl = endpoint

export function retryAfterSeconds(value: string | null): number | undefined {
  if (!value) return undefined
  const seconds = /^\d+$/.test(value) ? Number(value) : Math.ceil((Date.parse(value) - Date.now()) / 1000)
  return Number.isFinite(seconds) && seconds > 0 ? seconds : undefined
}
