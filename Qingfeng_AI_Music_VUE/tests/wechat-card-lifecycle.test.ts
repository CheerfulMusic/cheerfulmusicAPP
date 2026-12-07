// @vitest-environment jsdom
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'

const source = readFileSync('public/brand/wechat-card.js', 'utf8')
const card = { link: 'https://cheerfulmusic.com/s/' + 'a'.repeat(22), imgUrl: 'https://cheerfulmusic.com/cover.png',
  friendTitle: 'Song', timelineTitle: 'Song · Cheerful Music', description: 'Listen to this song' }

function prepare(response: unknown = { ok: true, json: async () => ({ appId: 'fixture', timestamp: 1, nonceStr: 'nonce', signature: 'signature' }) }) {
  const fetch = vi.fn().mockResolvedValue(response)
  const wx = { ready: vi.fn(), error: vi.fn(), config: vi.fn(), updateAppMessageShareData: vi.fn(), updateTimelineShareData: vi.fn() }
  const window = { wx } as unknown as Window
  runInNewContext(source, { document, location: new URL(card.link + '?from=timeline#share-timeline'), window, fetch, setTimeout, clearTimeout })
  const update = vi.fn()
  const stop = window.cheerfulWechatCard!.prepare(card, update)
  const sdk = document.querySelector<HTMLScriptElement>('script[src*="jweixin"]')!
  const load = () => sdk.onload!.call(sdk, new Event('load'))
  const ready = () => wx.ready.mock.calls[0]![0]()
  const acknowledge = () => {
    wx.updateAppMessageShareData.mock.calls[0]![0].success()
    wx.updateTimelineShareData.mock.calls[0]![0].success()
  }
  const reports = () => fetch.mock.calls.filter(([url]) => String(url).startsWith('/api/wechat/jssdk-error'))
    .map(([url]) => new URL(String(url), 'https://cheerfulmusic.com'))
  return { fetch, wx, update, stop, load, ready, acknowledge, reports }
}

beforeEach(() => { vi.useFakeTimers(); document.head.innerHTML = '' })
afterEach(() => { vi.clearAllTimers(); vi.useRealTimers(); document.head.innerHTML = '' })

it('gives signature verification its own deadline after a slow SDK download', async () => {
  const app = prepare()
  await vi.advanceTimersByTimeAsync(11_000)
  await app.load()
  await vi.advanceTimersByTimeAsync(2_000)
  app.ready()
  app.acknowledge()
  expect(app.update.mock.calls).toEqual([['ready']])
  expect(app.reports()).toHaveLength(0)
  app.stop()
})

it('accepts late share-data acknowledgments after reporting their timeout', async () => {
  const app = prepare()
  await app.load()
  app.ready()
  app.wx.updateAppMessageShareData.mock.calls[0]![0].success()
  await vi.advanceTimersByTimeAsync(12_000)
  expect(app.update).toHaveBeenLastCalledWith('failed')
  expect(Object.fromEntries(app.reports()[0]!.searchParams)).toEqual({ reason: 'CONFIG_FAILED', stage: 'SHARE_DATA', detail: 'TIMEOUT' })
  app.wx.updateTimelineShareData.mock.calls[0]![0].success()
  expect(app.update).toHaveBeenLastCalledWith('ready')
  app.stop()
})

it('distinguishes a signature HTTP failure without forwarding its body or URL', async () => {
  const app = prepare({ ok: false, status: 503, json: async () => ({ secret: 'must-not-be-reported' }) })
  await app.load()
  expect(app.wx.config).not.toHaveBeenCalled()
  const report = app.reports()[0]!
  expect(Object.fromEntries(report.searchParams)).toEqual({ reason: 'CONFIG_FAILED', stage: 'SIGNATURE', detail: 'HTTP_ERROR', status: '503' })
  expect(report.href).not.toContain('must-not-be-reported')
  expect(app.update).toHaveBeenLastCalledWith('failed')
  app.stop()
})

it('identifies a rejected JS API domain and ignores later ready callbacks', async () => {
  const app = prepare()
  await app.load()
  app.wx.error.mock.calls[0]![0]({ errMsg: 'config:invalid url domain https://private.example/?token=secret' })
  expect(Object.fromEntries(app.reports()[0]!.searchParams)).toEqual({ reason: 'CONFIG_FAILED', stage: 'SDK_CONFIG', detail: 'INVALID_DOMAIN' })
  app.ready()
  expect(app.wx.updateAppMessageShareData).not.toHaveBeenCalled()
  expect(app.reports()[0]!.href).not.toContain('secret')
  app.stop()
})

it('distinguishes an invalid signature response from a network rejection', async () => {
  const invalid = prepare({ ok: true, json: async () => { throw new SyntaxError('private response') } })
  await invalid.load()
  expect(Object.fromEntries(invalid.reports()[0]!.searchParams)).toEqual({ reason: 'CONFIG_FAILED', stage: 'SIGNATURE', detail: 'INVALID_RESPONSE' })
  invalid.stop()
  const offline = prepare()
  offline.fetch.mockRejectedValueOnce(new TypeError('private request URL'))
  await offline.load()
  expect(Object.fromEntries(offline.reports()[0]!.searchParams)).toEqual({ reason: 'CONFIG_FAILED', stage: 'SIGNATURE', detail: 'NETWORK' })
  offline.stop()
})

it('recovers from a slow signature response without attributing it to wx.config', async () => {
  const app = prepare()
  let finish!: (value: unknown) => void
  app.fetch.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  const loading = app.load()
  await vi.advanceTimersByTimeAsync(15_000)
  expect(Object.fromEntries(app.reports()[0]!.searchParams)).toEqual({ reason: 'CONFIG_FAILED', stage: 'SIGNATURE', detail: 'TIMEOUT' })
  finish({ ok: true, json: async () => ({ appId: 'fixture', timestamp: 1, nonceStr: 'nonce', signature: 'signature' }) })
  await loading
  app.ready()
  app.acknowledge()
  expect(app.update).toHaveBeenLastCalledWith('ready')
  app.stop()
})

it('keeps a disposed preparation from recovering or reporting failures', async () => {
  const app = prepare()
  await app.load()
  app.ready()
  app.stop()
  app.acknowledge()
  app.wx.error.mock.calls[0]![0]({ errMsg: 'config:invalid signature' })
  await vi.advanceTimersByTimeAsync(60_000)
  expect(app.update).not.toHaveBeenCalled()
  expect(app.reports()).toHaveLength(0)
})
