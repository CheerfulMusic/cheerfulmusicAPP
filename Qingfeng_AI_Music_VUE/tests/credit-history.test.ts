// @vitest-environment happy-dom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { createRouter, createMemoryHistory } from 'vue-router'
import { setLocale } from '../src/shared/i18n'
import { validResponse } from '../src/shared/http/response-contracts'
import CreditHistoryPage from '../src/modules/identity/pages/CreditHistoryPage.vue'
const state=vi.hoisted(()=>({load:vi.fn(),login:vi.fn(),owner:'owner-a',account:{value:{authenticated:true,email:'a@example.com'}}}))
vi.mock('../src/modules/identity/api/credit-history',()=>({loadCreditHistory:state.load}))
vi.mock('../src/shared/http/api-client',()=>({ensureCreator:async()=>{},currentCreatorId:()=>state.owner}))
vi.mock('../src/shared/identity/account-state',async()=>{
 const {ref}=await import('vue');state.account=ref({authenticated:true,email:'a@example.com'});return {accountState:state.account}
})
vi.mock('../src/shared/identity/logto-state',()=>({logtoState:{value:{authenticated:false}}}))
vi.mock('../src/shared/identity/login-dialog',()=>({showLoginDialog:state.login}))
const record={id:'a'.repeat(64),kind:'LYRICS',status:'REFUNDED',amount:0,charged:5,returned:5,
 createdAt:'2026-12-08T02:00:00Z',returnedAt:'2026-12-08T02:01:00Z',workId:'11111111-1111-4111-8111-111111111111',workTitle:'海边来信',workDeleted:false,availableFrom:null,availableUntil:null}
const result={balance:791,summary:{charged:5,returned:5,spent:0},items:[record],total:1,page:0,pageSize:20,nextCursor:null}
let wrapper:VueWrapper|undefined
beforeEach(()=>{vi.clearAllMocks();state.owner='owner-a';state.account.value={authenticated:true,email:'a@example.com'};state.load.mockResolvedValue(result);setLocale('zh-CN')})
afterEach(()=>{wrapper?.unmount();wrapper=undefined;setLocale('zh-CN')})
async function open(){const router=createRouter({history:createMemoryHistory(),routes:[{path:'/:pathMatch(.*)*',component:{template:'<main/>'}}]});await router.push('/account/credits');wrapper=mount(CreditHistoryPage,{global:{plugins:[router]}});await flushPromises();return wrapper}
it('shows one record with its charge and actual returned amount',async()=>{
 const view=await open();expect(view.findAll('.history-records li')).toHaveLength(1)
 expect(view.text()).toContain('扣除 5 积分，已退回 5 积分');expect(view.text()).toContain('791')
 expect(view.get('.history-work a').attributes('href')).toBe('/works/'+record.workId)
 await view.get('summary').trigger('click');expect(view.text()).toContain(record.id)
})
it('offers current activities in both scopes while preserving historical records and income filters',async()=>{
 state.load.mockResolvedValue({...result,items:[{...record,kind:'OTHER'}]})
 const view=await open()
 const options=()=>view.findAll('select')[1]!.findAll('option')
 const values=()=>options().map(option=>option.attributes('value'))
 expect(values()).toEqual(['ALL','MUSIC','LYRICS','REWRITE','DOWNLOAD'])
 expect(view.get('.history-record-top h2').text()).toBe('历史积分消费')
 await view.findAll('.history-tabs button')[1]!.trigger('click');await flushPromises()
 expect(values()).toEqual(['ALL','MUSIC','LYRICS','REWRITE','DOWNLOAD','INCOME','ADJUSTMENT','TOPUP','GIFT','MEMBERSHIP','REFUND'])
 expect(view.get('.history-record-top h2').text()).toBe('历史积分消费')
 setLocale('en');await flushPromises()
 expect(options().slice(0,4).map(option=>option.text())).toEqual(['All activities','Generate music','Generate lyrics','Lyrics and idea rewriting'])
 await view.findAll('select')[1]!.setValue('TOPUP');await flushPromises()
 expect(state.load.mock.lastCall?.[0]).toMatchObject({kind:'TOPUP',scope:'ALL'})
 await view.findAll('.history-tabs button')[0]!.trigger('click');await flushPromises()
 expect(values()).toEqual(['ALL','MUSIC','LYRICS','REWRITE','DOWNLOAD'])
 expect(state.load.mock.lastCall?.[0]).toMatchObject({kind:'ALL',scope:'CONSUMPTION'})
})
it('paginates and resets pagination when a filter changes',async()=>{
 state.load.mockResolvedValue({...result,total:25,nextCursor:'cursor1'});const view=await open()
 await view.get('.history-pagination button:last-child').trigger('click');await flushPromises()
 expect(state.load.mock.lastCall?.[0].page).toBe(1)
 expect(state.load.mock.lastCall?.[0].cursor).toBe('cursor1')
 await view.get('.history-pagination button:first-child').trigger('click');await flushPromises()
 expect(state.load.mock.lastCall?.[0].cursor).toBeUndefined()
 await view.get('.history-pagination button:last-child').trigger('click');await flushPromises()
 await view.findAll('select')[1]!.setValue('MUSIC');await flushPromises()
 expect(state.load.mock.lastCall?.[0]).toMatchObject({page:0,kind:'MUSIC',scope:'CONSUMPTION'})
 expect(state.load.mock.lastCall?.[0].cursor).toBeUndefined()
 await view.findAll('.history-tabs button')[1]!.trigger('click');await flushPromises()
 expect(state.load.mock.lastCall?.[0]).toMatchObject({page:0,kind:'ALL',scope:'ALL'})
})
it('shows a scheduled membership allocation with its real availability window in English',async()=>{
 setLocale('en');state.load.mockResolvedValue({...result,items:[{...record,kind:'MEMBERSHIP',status:'SCHEDULED',charged:0,returned:0,amount:100,
  availableFrom:'2027-01-01T00:00:00Z',availableUntil:'2027-02-01T00:00:00Z'}]})
 const view=await open();expect(view.text()).toContain('Membership credit allocation');expect(view.text()).toContain('Scheduled');expect(view.text()).toContain('Availability period')
 expect(view.text()).not.toContain('Membership credits received')
})
it('shows a refund as an independent credit in all activity, and refresh starts over',async()=>{
 state.load.mockResolvedValue({...result,total:30,nextCursor:'cursor1',summary:{charged:0,returned:5,spent:-5},items:[{...record,kind:'REFUND',charged:0,amount:5}]})
 const view=await open();await view.findAll('.history-tabs button')[1]!.trigger('click');await flushPromises()
 expect(view.text()).toContain('退分入账');expect(view.text()).toContain('+5');expect(view.text()).toContain('期间净扣分');expect(view.text()).not.toContain('扣除 0 积分')
 await view.get('.history-pagination button:last-child').trigger('click');await flushPromises()
 await view.get('.history-refresh').trigger('click');await flushPromises()
 expect(state.load.mock.lastCall?.[0].page).toBe(0);expect(state.load.mock.lastCall?.[0].cursor).toBeUndefined()
})
it('drops stale account data after logout and does not request guest history',async()=>{
 let resolve!:(value:typeof result)=>void;state.load.mockReturnValue(new Promise(r=>{resolve=r}))
 const view=await open();state.account.value={authenticated:false,email:''};await flushPromises()
 resolve(result);await flushPromises()
 expect(view.text()).toContain('登录后查看你的积分记录');expect(view.text()).not.toContain('海边来信');expect(view.text()).not.toContain('791')
 expect(state.load).toHaveBeenCalledTimes(1)
})
it('clears records on a creator change even if the displayed login stays the same',async()=>{
 const view=await open();expect(view.text()).toContain('海边来信')
 state.owner='owner-b';state.load.mockResolvedValue({...result,items:[],total:0,balance:0});window.dispatchEvent(new Event('qingfeng:identity-changed'));await flushPromises()
 expect(view.text()).not.toContain('海边来信');expect(view.text()).toContain('暂无符合条件的记录')
})
it('does not disguise an unavailable service as an empty history',async()=>{
 state.load.mockRejectedValue(new Error('offline'));const view=await open()
 expect(view.get('[role=alert]').text()).toContain('暂时无法读取积分记录');expect(view.text()).not.toContain('暂无符合条件的记录')
 state.load.mockResolvedValue({...result,items:[],total:0});await view.get('[role=alert] button').trigger('click');await flushPromises()
 expect(view.text()).toContain('暂无符合条件的记录')
})
it('renders translated labels and a deleted work without a broken link',async()=>{
 setLocale('en');state.load.mockResolvedValue({...result,items:[{...record,workId:null,workTitle:null,workDeleted:true}]});const view=await open()
 expect(view.text()).toContain('Credit history');expect(view.text()).toContain('Deleted work');expect(view.find('.history-work a').exists()).toBe(false)
})
it('translates activity labels provided dynamically by the server',async()=>{
 setLocale('en');state.load.mockResolvedValue({...result,items:[{...record,kind:'MUSIC'}]});const view=await open()
 expect(view.get('.history-record-top h2').text()).toBe('Generate music')
})
it('validates the paged response, including query strings and integer amounts',()=>{
 const path='app/credits/history?scope=ALL';expect(validResponse(path,'GET',result)).toBe(true)
 expect(validResponse(path,'GET',{...result,items:[{...record,amount:NaN}]})).toBe(false)
 expect(validResponse(path,'GET',{...result,items:[{...record,id:'internal-ref'}]})).toBe(false)
 expect(validResponse(path,'POST',result)).toBe(false)
})
