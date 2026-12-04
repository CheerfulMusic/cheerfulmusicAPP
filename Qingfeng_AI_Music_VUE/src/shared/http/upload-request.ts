/** Multipart transport with upload progress. The caller owns the timeout and response validation. */
export function uploadRequest(url: string, body: FormData, headers: Record<string, string>, signal: AbortSignal,
  withCredentials: boolean, progress: (percent: number | undefined) => void): Promise<Response> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    const cleanup = () => signal.removeEventListener('abort', abort)
    const abort = () => { xhr.abort(); cleanup(); reject(new DOMException('Upload aborted', 'AbortError')) }
    xhr.open('POST', url)
    xhr.withCredentials = withCredentials
    for (const [name, value] of Object.entries(headers)) xhr.setRequestHeader(name, value)
    xhr.upload.onprogress = event => progress(event.lengthComputable && event.total > 0
      ? Math.min(100, Math.round(event.loaded / event.total * 100)) : undefined)
    xhr.onload = () => {
      cleanup()
      try {
        const responseHeaders = new Headers()
        for (const line of xhr.getAllResponseHeaders().trim().split(/[\r\n]+/)) {
          const colon = line.indexOf(':')
          if (colon > 0) responseHeaders.append(line.slice(0, colon), line.slice(colon + 1).trim())
        }
        resolve(new Response(xhr.responseText || null, { status: xhr.status, headers: responseHeaders }))
      } catch (error) {
        reject(error)
      }
    }
    xhr.onerror = () => { cleanup(); reject(new TypeError('Upload network failure')) }
    signal.addEventListener('abort', abort, { once: true })
    if (signal.aborted) { abort(); return }
    progress(0)
    xhr.send(body)
  })
}
