// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import { uploadRequest } from '../src/shared/http/upload-request'

class UploadFixture {
  static latest: UploadFixture
  upload = { onprogress: undefined as undefined | ((event: Partial<ProgressEvent>) => void) }
  onload?: () => void
  onerror?: () => void
  open = vi.fn()
  setRequestHeader = vi.fn()
  send = vi.fn()
  abort = vi.fn()
  withCredentials = false
  status = 200
  responseText = '{"saved":true}'
  getAllResponseHeaders = () => 'Content-Type: application/json\r\nX-Example: value\r\n'
  constructor() { UploadFixture.latest = this }
}
afterEach(() => vi.unstubAllGlobals())

it('reports actual byte progress and preserves cookies, CSRF and response headers', async () => {
  vi.stubGlobal('XMLHttpRequest', UploadFixture)
  const progress = vi.fn()
  const body = new FormData()
  const request = uploadRequest('/api/upload', body, { 'X-XSRF-TOKEN': 'fixture' }, new AbortController().signal, true, progress)
  const xhr = UploadFixture.latest
  expect(xhr.open).toHaveBeenCalledWith('POST', '/api/upload')
  expect(xhr.withCredentials).toBe(true)
  expect(xhr.setRequestHeader).toHaveBeenCalledWith('X-XSRF-TOKEN', 'fixture')
  expect(xhr.send).toHaveBeenCalledWith(body)
  xhr.upload.onprogress?.({ lengthComputable: true, loaded: 20, total: 80 })
  xhr.upload.onprogress?.({ lengthComputable: false })
  expect(progress.mock.calls).toEqual([[0], [25], [undefined]])
  xhr.onload?.()
  const response = await request
  expect(await response.json()).toEqual({ saved: true })
  expect(response.headers.get('X-Example')).toBe('value')
})

it('aborts the transport on the caller timeout and leaves network failures retryable', async () => {
  vi.stubGlobal('XMLHttpRequest', UploadFixture)
  const controller = new AbortController()
  const request = uploadRequest('/api/upload', new FormData(), {}, controller.signal, false, vi.fn())
  const rejected = expect(request).rejects.toMatchObject({ name: 'AbortError' })
  controller.abort()
  await rejected
  expect(UploadFixture.latest.abort).toHaveBeenCalledOnce()
  const retry = uploadRequest('/api/upload', new FormData(), {}, new AbortController().signal, false, vi.fn())
  const networkFailure = expect(retry).rejects.toBeInstanceOf(TypeError)
  UploadFixture.latest.onerror?.()
  await networkFailure
})
