// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import SummitRewardCard from '../src/modules/music-events/SummitRewardCard.vue'
import SummitPublicBadge from '../src/modules/music-events/SummitPublicBadge.vue'
const api = vi.hoisted(() => ({ request:vi.fn(), state:'AWARDED', certificate:true }))
vi.mock('../src/shared/http/api-client', () => ({
  ensureCreator:async () => {}, requestJson:api.request, ApiError:class extends Error {}
}))
vi.mock('../src/shared/i18n', () => ({t:(key:string)=>key,formatDate:(date:string)=>date}))
const issued = {id:'certificate',number:'NYC-C-fixture',creatorName:'Alex Morgan',songTitle:'Private draft title',workId:'work',issuedAt:'2026-12-09T18:00:00Z',acknowledged:false}
const pages:ReturnType<typeof mount>[]=[]
beforeEach(() => {
  api.state='AWARDED'; api.certificate=true
  vi.clearAllMocks()
  vi.useFakeTimers()
  Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value(){this.open=true}})
  Object.defineProperty(HTMLDialogElement.prototype,'close',{configurable:true,value(){this.open=false;this.dispatchEvent(new Event('close'))}})
  api.request.mockImplementation(async (path:string) => {
    if(path.startsWith('public/artists/'))return {certificate:{creatorName:'Public Artist',issuedAt:issued.issuedAt}}
    if(path.startsWith('app/summit/reward/certificate-acknowledge'))return {show:true}
    if(path.startsWith('app/summit/reward/certificate'))return {certificate:api.certificate?issued:null}
    if(path.endsWith('/code'))return {code:'123456',expiresAt:new Date(Date.now()+120000).toISOString(),badgeNumber:'NYC-027'}
    return {state:api.state,badgeNumber:api.state==='SOLD_OUT'?null:'NYC-027',claimOpen:true,claimedAt:api.state==='CLAIMED'?'2026-12-09T19:00:00Z':null}
  })
})
afterEach(() => { pages.splice(0).forEach(p=>p.unmount()); vi.useRealTimers() })
async function open() {
  const page=mount(SummitRewardCard,{props:{workId:'work'},global:{stubs:{RouterLink:{template:'<a><slot /></a>'}}}})
  pages.push(page); await flushPromises(); return page
}
it('opens pickup from the first-song dialog and hides its code after staff redemption while preserving the certificate', async () => {
  const page=await open()
  expect(page.get('.reward-celebration').attributes('open')).toBeDefined()
  expect(page.get('.reward-celebration .gift-location').text()).toContain('Booth 517')
  expect(page.get('.reward-gift-section .gift-location').text()).toContain('Booth 517')
  await page.get('.reward-celebration .gift-action button').trigger('click'); await flushPromises()
  expect(page.get('.reward-code-dialog .gift-location').text()).toContain('Booth 517')
  expect(page.get('.reward-code').text()).toBe('123 456')
  api.state='CLAIMED'
  await vi.advanceTimersByTimeAsync(5100); await flushPromises()
  expect(page.find('.reward-code').exists()).toBe(false)
  expect(page.get('.reward-code-dialog').text()).toContain('挂件已领取')
  await page.get('.reward-honor-record').trigger('click')
  expect(page.get('.certificate-dialog img').attributes('alt')).toContain('Private draft title')
  expect(page.find('.certificate-save').exists()).toBe(false)
})
it('retains the badge for an account after the gift limit without showing a pickup action', async () => {
  api.state='SOLD_OUT'
  const page=await open()
  expect(page.find('.reward-honor-record').exists()).toBe(true)
  expect(page.find('.gift-action').exists()).toBe(false)
})
it('hides expired pickup digits and lets the owner obtain a fresh code', async () => {
  const page=await open()
  await page.get('.reward-celebration .gift-action button').trigger('click'); await flushPromises()
  await vi.advanceTimersByTimeAsync(121000); await flushPromises()
  expect(page.find('.reward-code').exists()).toBe(false)
  await page.get('.reward-code-dialog .creation-primary').trigger('click'); await flushPromises()
  expect(page.get('.reward-code').text()).toBe('123 456')
})
it('renders a visitor badge with public certificate data and never reads the owner reward API', async () => {
  const page=mount(SummitPublicBadge,{props:{artistId:'public-id'}});pages.push(page);await flushPromises()
  await page.get('.badge-pin').trigger('click')
  const source=decodeURIComponent(page.get('.creator-certificate').attributes('src')!)
  expect(source).toContain('Public Artist')
  expect(source).not.toContain('Private draft title')
  expect(page.text()).not.toContain('熊猫')
  expect(api.request.mock.calls.every(([path])=>path.startsWith('public/artists/'))).toBe(true)
})
