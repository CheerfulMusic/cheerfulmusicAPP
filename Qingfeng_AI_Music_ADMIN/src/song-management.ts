export type SongSource = 'WORK' | 'UPLOAD' | 'SAMPLE'
export type ManagedSong = { source: SongSource; id: string; title: string; artist: string; ownerId: string | null
  status: 'PUBLIC' | 'PRIVATE' | 'DELETED'; recordings: number; createdAt: string | null; cover: string; duration?: number | null
  ownerEmail?: string | null; awaitingTitle?: boolean; selectedRecordingId?: string | null }
export type SongRecording = { id: string; title: string; version: number | null; origin: string; contentType: string
  bytes: number; duration: number | null; createdAt: string | null; fingerprint: string; audio: string; nativeWav: boolean }
export type ManagedSongDetail = { song: ManagedSong; recordings: SongRecording[]
  distributions: { id: string; status: string }[]; usage: { placement: string; draft: boolean; published: boolean }[] }
export type SongTaskKind = 'MP3' | 'WAV' | 'SEPARATE' | 'TIMELINE'
export type SongTask = { id: string; recording: string; fingerprint: string; kind: SongTaskKind
  state: 'QUEUED' | 'RUNNING' | 'WAITING' | 'REVIEW' | 'READY' | 'FAILED' | 'UNKNOWN'
  actor: string; actorName: string; processor: string; error: string | null; createdAt: string; updatedAt: string }
export type SongLyricLine = { text: string; start: number; end: number }
export type ManagedSongLyrics = { status: string; text: string; lines: SongLyricLine[]; textSource: string }
export type SongCapabilities = { ready: boolean; canDownload: boolean; canProcess: boolean; canEdit: boolean
  conversion: boolean; separation: boolean; timing: boolean }
export type ManagedSongFilters = { q: string; user?: string; source: string; status: string; after?: string; before?: string }
export interface SongManagementClient {
  capabilities(): Promise<SongCapabilities>
  list(filters: ManagedSongFilters, page: number): Promise<{ items: ManagedSong[]; hasMore: boolean }>
  detail(song: ManagedSong): Promise<ManagedSongDetail>
  tasks(song: ManagedSong): Promise<SongTask[]>
  audit(song: ManagedSong): Promise<{ actor_name: string; recording_id: string; action: string; occurred_at: string }[]>
  lyrics(song: ManagedSong, recording: SongRecording, job?: string): Promise<ManagedSongLyrics>
  storage(song: ManagedSong, recording: SongRecording): Promise<{ audio: string; ossConfigured: boolean; checkedAt: string }>
  prepare(song: ManagedSong, recording: SongRecording, kind: SongTaskKind): Promise<SongTask>
  retry(song: ManagedSong, recording: SongRecording, job: string): Promise<SongTask>
  approve(song: ManagedSong, recording: SongRecording, job: string): Promise<SongTask>
  reconcile(song: ManagedSong, recording: SongRecording, job: string): Promise<SongTask>
}
export const songSourceLabels: Record<SongSource, string> = { WORK: '用户创作', UPLOAD: '运营上传', SAMPLE: '站内样曲' }
export const songTaskLabels: Record<SongTaskKind, string> = { MP3: 'MP3 转换', WAV: 'WAV 转换', SEPARATE: '伴奏 / 人声分离', TIMELINE: '歌词时间轴' }
export const songStateLabels: Record<SongTask['state'], string> = { QUEUED: '等待处理', RUNNING: '处理中', WAITING: '等待识别结果', REVIEW: '待核对时间轴', READY: '已完成', FAILED: '处理失败', UNKNOWN: '结果待确认' }
export const songTaskErrors: Record<string, string> = {
  SOURCE_CHANGED: '原录音已更新，请刷新详情后重新准备。', PROCESSOR_UNAVAILABLE: '当前处理服务尚未就绪，请联系管理员。',
  SEPARATION_DURATION_LIMIT: '伴奏分离支持 15 分钟以内的录音。', AUDIO_DURATION_LIMIT: '处理支持 60 分钟以内的录音。',
  INVALID_OUTPUT: '生成文件不完整或超过 128 MB，请联系管理员核对。', OSS_VERIFICATION_FAILED: '生成文件未通过云端存储校验，请核对资源后重试。',
  TIMELINE_PROVIDER_REJECTED: '歌词识别服务未接受本次请求，请核对录音后重试。', TIMELINE_TIMEOUT: '歌词识别等待超时，可联系管理员核对旧任务回执。',
  INVALID_AUDIO_DURATION: '无法读取录音时长，请检查音频文件。', INVALID_TIMELINE: '识别时间超出录音范围或格式异常，需要重新核对。',
  EMPTY_TIMELINE: '没有识别到有效歌词时间轴，纯音乐可保留无歌词状态。', TIMELINE_TEXT_MISMATCH: '识别内容与原歌词不一致，需要人工核对。',
  AUDIO_PROCESSING_FAILED: '音频处理未完成，请联系管理员核对转换或分离服务后重试。',
}
export function managedSongPath(song: Pick<ManagedSong, 'source' | 'id'>) { return '/songs/' + song.source + '/' + encodeURIComponent(song.id) }
export function managedRecordingPath(song: ManagedSong, recording: SongRecording) { return managedSongPath(song) + '/recordings/' + encodeURIComponent(recording.id) }
export function currentTask(tasks: SongTask[], recording: SongRecording | undefined, kind: SongTaskKind) {
  return recording && tasks.find(task => task.recording === recording.id && task.fingerprint === recording.fingerprint && task.kind === kind)
}
export function songDownloadPath(song: ManagedSong, recording: SongRecording, kind: 'MP3' | 'WAV' | 'TIMELINE' | 'COVER', task?: SongTask, vocal = false) {
  const base = '/api/admin' + managedRecordingPath(song, recording)
  if (kind === 'COVER') return '/api/admin' + managedSongPath(song) + '/cover?download=true'
  if (kind === 'TIMELINE') return base + '/lyrics?' + new URLSearchParams({ download: 'true', fingerprint: recording.fingerprint, ...(task ? { job: task.id } : {}) })
  if (task) return base + '/tasks/' + encodeURIComponent(task.id) + '/download?vocal=' + vocal
  return base + '/audio?' + new URLSearchParams({ download: 'true', fingerprint: recording.fingerprint })
}
export function downloadedFilename(header: string | null, fallback: string) {
  const encoded = header?.match(/filename\*=UTF-8''([^;]+)/i)?.[1]
  const plain = header?.match(/filename="([^"]+)"/i)?.[1]
  let name = plain || fallback
  if (encoded) try { name = decodeURIComponent(encoded) } catch { /* Keep the safe fallback. */ }
  return Array.from(name.replace(/[\x00-\x1f\x7f<>:"/\\|?*]/g, '_').replace(/[. ]+$/, '')).slice(0, 150).join('') || fallback
}

/** Validate the response before creating a file; a JSON error must never become AUDIO.json. */
export async function downloadManagedSong(path: string, fallback: string) {
  if (!path.startsWith('/api/admin/songs/')) throw new Error('下载地址无效')
  const response = await fetch(path, { credentials: 'same-origin', cache: 'no-store', headers: { Accept: 'audio/*, image/*, text/plain' } })
  const type = response.headers.get('Content-Type')?.split(';', 1)[0]?.toLowerCase() ?? ''
  if (!response.ok || !/^(audio\/|image\/|text\/plain$)/.test(type)) {
    const message = await response.json().catch(() => null) as { message?: unknown } | null
    const error = new Error(typeof message?.message === 'string' ? message.message : response.status === 401 ? '登录已过期，请重新登录后下载' : '文件尚未准备好，请刷新任务状态后重试')
    Object.assign(error, { status: response.status })
    throw error
  }
  const blob = await response.blob()
  if (!blob.size) throw new Error('下载文件为空，请核对资源状态')
  const href = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = href; anchor.download = downloadedFilename(response.headers.get('Content-Disposition'), fallback)
  document.body.append(anchor); anchor.click(); anchor.remove()
  setTimeout(() => URL.revokeObjectURL(href), 60000)
}
