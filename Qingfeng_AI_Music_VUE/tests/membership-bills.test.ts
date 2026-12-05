// @vitest-environment jsdom
import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import MembershipBills from '../src/modules/identity/components/MembershipBills.vue'
import { requestJson } from '../src/shared/http/api-client'
import { setLocale } from '../src/shared/i18n'
vi.mock('../src/shared/http/api-client',()=>({requestJson:vi.fn()}))
const request=vi.mocked(requestJson)
afterEach(()=>{request.mockReset();setLocale('zh-CN')})
const settle=async()=>{for(let i=0;i<5;i++){await Promise.resolve();await nextTick()}}
it('shows verified gross upgrade payments and original expiry without exposing payment actions',async()=>{
  setLocale('zh-CN')
  request.mockResolvedValue({items:[{id:'upgrade-original',kind:'UPGRADE',plan:'standard',amountMinor:1920,credits:200,currency:'USD',state:'PAID',startsAt:'2026-12-01T00:00:00Z',endsAt:'2027-01-01T00:00:00Z',createdAt:'2026-12-04T00:00:00Z',refundMinor:0}],hasMore:false})
  const root=document.createElement('div'),app=createApp(MembershipBills);app.mount(root)
  try {
    await settle();expect(root.textContent).toContain('会员升级');expect(root.textContent).toContain('19.20');expect(root.textContent).toContain('200');expect(root.textContent).toContain('upgrade-original')
    expect(root.querySelectorAll('a')).toHaveLength(0)
    expect(request.mock.calls.map(c=>c[0])).toEqual(['app/membership/bills?page=0'])
    setLocale('en');await settle();expect(root.textContent).toContain('Upgrade')
  } finally{app.unmount()}
})
it('shows history failure and can retry without changing a balance or creating an order',async()=>{
  request.mockRejectedValueOnce(new Error('offline')).mockResolvedValue({items:[],hasMore:false})
  const root=document.createElement('div'),app=createApp(MembershipBills);app.mount(root)
  try {
    await settle();expect(root.querySelector('[role=alert]')).not.toBeNull()
    root.querySelector('button')!.click();await settle();expect(root.querySelector('[role=alert]')).toBeNull()
    expect(request.mock.calls.every(c=>c.length===1)).toBe(true)
  } finally{app.unmount()}
})
it('shows pending renewal bills with the verified amount in both languages',async()=>{
  request.mockResolvedValue({items:[{id:'renewal-original',kind:'RENEWAL',plan:'standard',amountMinor:3108,credits:300,currency:'USD',state:'PENDING',startsAt:'2026-12-04T00:00:00Z',endsAt:'2027-01-04T00:00:00Z',createdAt:'2026-12-04T00:00:00Z',refundMinor:0}],hasMore:false})
  const root=document.createElement('div'),app=createApp(MembershipBills);app.mount(root)
  try {
    await settle();expect(root.textContent).toContain('会员续费');expect(root.textContent).toContain('待付款');expect(root.textContent).toContain('31.08')
    setLocale('en');await settle();expect(root.textContent).toContain('Renewal');expect(root.textContent).toContain('Pending')
  }finally{app.unmount()}
})
