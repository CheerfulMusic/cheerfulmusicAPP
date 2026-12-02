export type AudioFormat = 'wav' | 'mp3'

export class AudioDownloadError extends Error {
  readonly status: number
  constructor(status: number, message: string) { super(message); this.status = status }
}

/** Validate the response before the browser is allowed to save any bytes. */
export async function fetchAudioDownload(url: string, format: AudioFormat, title: string,
  fetcher: typeof fetch = fetch): Promise<{ blob: Blob; filename: string }> {
  const [path, query = ''] = url.split('?', 2)
  const params = new URLSearchParams(query)
  params.set('download', 'true')
  params.set('format', format)
  let response: Response
  try {
    response = await fetcher(path + '?' + params.toString(), {
      credentials: 'same-origin', cache: 'no-store', signal: AbortSignal.timeout(180_000),
      headers: { Accept: format === 'wav' ? 'audio/wav, application/json' : 'audio/mpeg, application/json' },
    })
  } catch {
    throw new AudioDownloadError(0, '音频下载连接中断或超时，请稍后重试。')
  }
  const type = (response.headers.get('Content-Type') || '').split(';')[0].trim().toLowerCase()
  if (!response.ok || type === 'application/json' || type === 'application/problem+json') {
    const payload = await response.json().catch(() => null) as { message?: unknown } | null
    const fallback = response.status === 401 ? '登录已过期，请重新登录。'
      : response.status === 403 ? '当前账号没有下载权限。'
      : response.status === 503 ? '音频格式转换暂不可用，请联系管理员；也可尝试下载另一种格式。'
      : '音频下载失败，请刷新申请后重试。'
    throw new AudioDownloadError(response.status, typeof payload?.message === 'string' && payload.message ? payload.message : fallback)
  }
  const types = format === 'wav' ? ['audio/wav', 'audio/x-wav', 'audio/vnd.wave'] : ['audio/mpeg', 'audio/mp3']
  if (response.status === 206)
    throw new AudioDownloadError(response.status, '服务器只返回了部分音频，已取消下载，请重新下载完整文件。')
  if (!types.includes(type) && type !== 'application/octet-stream')
    throw new AudioDownloadError(response.status, '服务器未返回有效音频，已取消下载，请联系管理员。')
  const maxBytes = 128 * 1024 * 1024
  if (Number(response.headers.get('Content-Length')) > maxBytes)
    throw new AudioDownloadError(response.status, '音频超过下载大小限制，请联系管理员。')
  let blob: Blob
  try { blob = await response.blob() }
  catch { throw new AudioDownloadError(0, '音频下载中断，请稍后重试。') }
  if (blob.size <= (format === 'wav' ? 44 : 3) || blob.size > maxBytes)
    throw new AudioDownloadError(response.status, '音频文件为空、不完整或过大，已取消下载。')
  const bytes = new Uint8Array(await blob.slice(0, 12).arrayBuffer())
  const ascii = (start: number, end: number) => String.fromCharCode(...bytes.slice(start, end))
  const valid = format === 'wav' ? ascii(0, 4) === 'RIFF' && ascii(8, 12) === 'WAVE'
    : ascii(0, 3) === 'ID3' || bytes[0] === 0xff && (bytes[1]! & 0xe0) === 0xe0
  if (!valid) throw new AudioDownloadError(response.status, '音频格式与所选格式不符，已取消下载，请联系管理员。')
  const name = title.replace(/[<>:"/\\|?*\u0000-\u001f]/g, '_').trim().slice(0, 120) || 'release-audio'
  return { blob, filename: name + '.' + format }
}
