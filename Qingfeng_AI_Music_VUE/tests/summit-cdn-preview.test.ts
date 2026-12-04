import { createHash } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import type { IncomingMessage, ServerResponse } from 'node:http'
import type { Connect, ViteDevServer } from 'vite'
import { beforeEach, expect, it, vi } from 'vitest'
import { summitCdnPreview } from '../build/summit-cdn-preview'

vi.mock('node:fs/promises', () => ({ readFile: vi.fn() }))

const file = 'nyc-summit-local-song-b12345678901-original.mp3'
const media = '/media/recommendations/' + file
const key = 'qingfeng/recommendation-samples/20261128/original/b12345678901/' + file
const settings = [
  'qingfeng.cdn.enabled=true',
  'qingfeng.cdn.domain=https://media.cheerfulmusic.com',
  'qingfeng.cdn.key-primary=fixture-secret',
].join('\n')

beforeEach(() => {
  vi.mocked(readFile).mockReset().mockImplementation(async path => path === 'registry'
    ? '    Map.entry("recommendations/' + file + '", "' + key + '"),\r\n'
    : settings)
})

async function request(url: string, method = 'GET', remoteAddress = '127.0.0.1', audioViaBackend = false) {
  const use = vi.fn<(handler: Connect.NextHandleFunction) => void>()
  const hook = summitCdnPreview('registry', 'properties', audioViaBackend).configureServer
  if (typeof hook !== 'function') throw new Error('Missing preview middleware')
  await hook.call({} as ThisParameterType<typeof hook>, { middlewares: { use } } as unknown as ViteDevServer)
  const end = vi.fn(), writeHead = vi.fn().mockReturnValue({ end }), next = vi.fn()
  await use.mock.calls[0]![0]({ url, method, socket: { remoteAddress } } as IncomingMessage,
    { writeHead } as unknown as ServerResponse, next)
  return { writeHead, next }
}

it('serves a fresh CDN redirect for a registered summit track even when the request includes a retry query', async () => {
  const { writeHead, next } = await request(media + '?reauth=1', 'HEAD')
  expect(next).not.toHaveBeenCalled()
  expect(writeHead).toHaveBeenCalledWith(302, expect.objectContaining({ 'Cache-Control': 'no-store' }))
  const target = new URL(writeHead.mock.calls[0]![1].Location)
  expect(target.origin).toBe('https://media.cheerfulmusic.com')
  expect(target.pathname).toBe('/' + key)
  const parts = target.searchParams.get('auth_key')!.split('-')
  expect(parts).toMatchObject([expect.stringMatching(/^\d+$/), expect.stringMatching(/^[a-f0-9]{32}$/), '0', expect.any(String)])
  expect(parts[3]).toBe(createHash('md5').update(['/' + key, ...parts.slice(0, 3), 'fixture-secret'].join('-')).digest('hex'))
  expect(target.href).not.toContain('fixture-secret')
})

it('keeps real local audio behind backend login and preview authorization', async () => {
  const { writeHead, next } = await request(media, 'GET', '127.0.0.1', true)
  expect(writeHead).not.toHaveBeenCalled()
  expect(next).toHaveBeenCalledOnce()
  expect(readFile).not.toHaveBeenCalled()
})

it.each([
  [media.replace('b12345678901', '000000000000'), 'GET', '127.0.0.1'],
  [media, 'POST', '127.0.0.1'],
  [media, 'GET', '192.0.2.10'],
  ['/api/app/works/1/audio/2', 'GET', '127.0.0.1'],
])('continues without signing %s (%s, %s)', async (url, method, remoteAddress) => {
  const { writeHead, next } = await request(url, method, remoteAddress)
  expect(writeHead).not.toHaveBeenCalled()
  expect(next).toHaveBeenCalledOnce()
  expect(readFile).not.toHaveBeenCalledWith('properties', 'utf8')
})
