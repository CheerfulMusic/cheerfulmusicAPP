// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import { requestJson } from '../src/shared/http/api-client'

const id = '22222222-2222-4222-8222-222222222222'
const path = 'app/inspiration/rewrite'
const body = { language: 'zh-CN', text: '合成素材', requestKey: '11111111-1111-4111-8111-111111111111' }
const required = (total = 2) => Response.json({
  code: 'CREATION_QUOTE_REQUIRED', quote: { id, items: { REWRITE: 2 }, total },
}, { status: 428 })
afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks() })

it('only sends the receipt after the user accepts the displayed item price', async () => {
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(true)
  const send = vi.fn<typeof fetch>().mockResolvedValueOnce(required()).mockResolvedValueOnce(Response.json({ text: '结果' }))
  vi.stubGlobal('fetch', send)
  await expect(requestJson(path, 'POST', body)).resolves.toEqual({ text: '结果' })
  expect(confirm.mock.calls[0]?.[0]).toContain('2')
  expect(send.mock.calls.map(call => call[0])).toEqual(['/api/app/inspiration/rewrite/submit','/api/app/inspiration/rewrite/submit'])
  expect(new Headers(send.mock.calls[0]?.[1]?.headers).has('X-Creation-Confirmation')).toBe(false)
  expect(new Headers(send.mock.calls[1]?.[1]?.headers).get('X-Creation-Confirmation')).toBe(id)
  expect(send.mock.calls[0]?.[1]?.body).toBe(send.mock.calls[1]?.[1]?.body)
})

it('stops on cancellation or an inconsistent quote', async () => {
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false)
  const send = vi.fn<typeof fetch>().mockResolvedValueOnce(required()).mockResolvedValueOnce(required(50))
  vi.stubGlobal('fetch', send)
  await expect(requestJson(path,'POST',body)).rejects.toMatchObject({ code: 'CREATION_CANCELLED' })
  await expect(requestJson(path,'POST',body)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  expect(confirm).toHaveBeenCalledTimes(1)
  expect(send).toHaveBeenCalledTimes(2)
})
