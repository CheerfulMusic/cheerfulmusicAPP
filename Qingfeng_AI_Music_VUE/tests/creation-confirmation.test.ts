// @vitest-environment jsdom
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { requestJson, uploadForm, resetCreatorSession, ensureCreator } from '../src/shared/http/api-client'
import CreationConfirmationDialog from '../src/shared/creation/CreationConfirmationDialog.vue'
import { confirmCreation, creationConfirmation, interruptCreationConfirmation } from '../src/shared/creation/confirmation'
import { setLocale } from '../src/shared/i18n'

const id = '22222222-2222-4222-8222-222222222222'
const key = '11111111-1111-4111-8111-111111111111'
const body = { language: 'zh-CN', requestKey: key, workVersion: 0 }
const revision = { id:'revision',workId:'work',workVersion:0,title:'歌',lyrics:'歌词',confirmed:false }
const required = (items: Record<string,number>, total=Object.values(items).reduce((a,b)=>a+b,0), receipt=id) =>
  Response.json({code:'CREATION_QUOTE_REQUIRED',quote:{id:receipt,items,total}}, {status:428})
let host: VueWrapper
beforeEach(() => {
  resetCreatorSession(); setLocale('zh-CN'); document.documentElement.lang='zh-CN'
  Object.defineProperties(HTMLDialogElement.prototype, {
    showModal: {configurable:true,value(this:HTMLDialogElement){this.open=true}},
    close: {configurable:true,value(this:HTMLDialogElement){this.open=false}},
  })
  vi.spyOn(window,'confirm').mockReturnValue(false) // Reproduce an embedded browser suppressing JS dialogs.
  host=mount(CreationConfirmationDialog,{attachTo:document.body})
})
afterEach(() => { host.unmount(); document.body.innerHTML=''; vi.unstubAllGlobals(); vi.restoreAllMocks() })
const buttons=()=>[document.querySelector<HTMLButtonElement>('.creation-confirm-secondary')!,document.querySelector<HTMLButtonElement>('.creation-confirm-primary')!]
async function answer(yes=true){await flushPromises();buttons()[yes?1:0]!.click();await flushPromises()}

it.each([
  ['custom lyrics','app/works/work/lyrics/generate',{LYRICS:0},revision],
  ['music','app/works/work/generations',{MUSIC:5},{id:'task',revisionId:'revision',status:'QUEUED',title:'歌'}],
  ['quick creation','app/works/work/quick-creations',{LYRICS:0,MUSIC:5},{id:'flow',workId:'work',status:'QUEUED',revisionId:null,taskId:null,errorCode:null,canRetry:false,createdAt:'2026-12-08T00:00:00Z'}],
] as const)('confirms %s inside the page, with the same request body and one approved submission',async(_name,path,items,result)=>{
  const send=vi.fn<typeof fetch>().mockResolvedValueOnce(required(items)).mockResolvedValueOnce(Response.json(result))
  vi.stubGlobal('fetch',send)
  const pending=requestJson(path,'POST',body)
  await flushPromises()
  expect(send).toHaveBeenCalledTimes(1)
  expect(document.querySelector('dialog')?.open).toBe(true)
  expect(creationConfirmation.value?.total).toBe(Object.values(items).reduce<number>((a,b)=>a+b,0))
  const approve=buttons()[1]!
  approve.click();approve.click()
  await expect(pending).resolves.toEqual(result)
  expect(window.confirm).not.toHaveBeenCalled()
  expect(send).toHaveBeenCalledTimes(2)
  expect(new Headers(send.mock.calls[0]![1]?.headers).has('X-Creation-Confirmation')).toBe(false)
  expect(new Headers(send.mock.calls[1]![1]?.headers).get('X-Creation-Confirmation')).toBe(id)
  expect(send.mock.calls[1]![1]?.body).toBe(send.mock.calls[0]![1]?.body)
})

it('retains the original photo FormData, request key and file after in-page consent',async()=>{
  const send=vi.fn<typeof fetch>().mockImplementation(async(url,init)=>{
    if(String(url).endsWith('/csrf'))return Response.json({token:'csrf'})
    if(String(url).endsWith('/session'))return Response.json({creatorId:'owner'})
    return new Headers(init?.headers).has('X-Creation-Confirmation')?Response.json(revision):required({LYRICS:0})
  })
  vi.stubGlobal('fetch',send)
  const form=new FormData();form.append('photo',new File(['image'],'image.jpg',{type:'image/jpeg'}));form.set('requestKey',key)
  const pending=uploadForm('app/works/work/lyrics/generate-photo',form)
  await flushPromises()
  expect(creationConfirmation.value?.title).toBe('确认生成歌词')
  await answer()
  await expect(pending).resolves.toEqual(revision)
  const posts=send.mock.calls.filter(c=>String(c[0]).endsWith('generate-photo/submit'))
  expect(posts).toHaveLength(2)
  expect(posts.every(c=>c[1]?.body===form)).toBe(true)
  expect((posts[1]![1]!.body as FormData).get('requestKey')).toBe(key)
  expect(window.confirm).not.toHaveBeenCalled()
})

it('only explicit cancellation produces the cancellation message and never submits consent',async()=>{
  const send=vi.fn<typeof fetch>().mockResolvedValue(required({MUSIC:5}));vi.stubGlobal('fetch',send)
  const pending=requestJson('app/works/work/generations','POST',body)
  const rejected=expect(pending).rejects.toMatchObject({code:'CREATION_CANCELLED'})
  await answer(false);await rejected
  expect(send).toHaveBeenCalledTimes(1)
})

it('rejects malformed prices before asking, without approving or charging',async()=>{
  const send=vi.fn<typeof fetch>().mockResolvedValue(required({MUSIC:5},50));vi.stubGlobal('fetch',send)
  await expect(requestJson('app/works/work/generations','POST',body)).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  expect(creationConfirmation.value).toBeNull();expect(send).toHaveBeenCalledTimes(1)
})

it('interrupts navigation without disguising it as cancellation or an unknown paid request',async()=>{
  const send=vi.fn<typeof fetch>().mockResolvedValue(required({MUSIC:5}));vi.stubGlobal('fetch',send)
  const pending=requestJson('app/works/work/generations','POST',body)
  const rejected=expect(pending).rejects.toMatchObject({status:409,code:'CREATION_CONFIRMATION_INTERRUPTED'})
  await flushPromises();interruptCreationConfirmation();await rejected
  expect(send).toHaveBeenCalledTimes(1)
})

it('rejects another pending action instead of queuing another unseen purchase',async()=>{
  const options={title:'确认',message:'内容',confirmLabel:'继续'}
  const one=confirmCreation(options)
  await expect(confirmCreation(options)).rejects.toThrow('请先处理')
  await answer(false);expect(await one).toBe(false)
})

it('does not submit after the creator changes while confirmation is visible',async()=>{
  const send=vi.fn<typeof fetch>().mockImplementation(async url=>String(url).endsWith('/csrf')?Response.json({token:'csrf'}):String(url).endsWith('/session')?Response.json({creatorId:'old-owner'}):required({MUSIC:5}))
  vi.stubGlobal('fetch',send);await ensureCreator()
  const pending=requestJson('app/works/work/generations','POST',body)
  const rejected=expect(pending).rejects.toMatchObject({code:'CREATOR_SESSION_CHANGED'})
  await flushPromises();resetCreatorSession();await answer();await rejected
  expect(send.mock.calls.filter(c=>String(c[0]).endsWith('/generations/submit'))).toHaveLength(1)
})

it('retains the original key after a lost submit response, never retries a POST automatically',async()=>{
  const send=vi.fn<typeof fetch>().mockResolvedValueOnce(required({MUSIC:5})).mockRejectedValueOnce(new TypeError('network'))
  vi.stubGlobal('fetch',send)
  const pending=requestJson('app/works/work/generations','POST',body)
  const failed=expect(pending).rejects.toMatchObject({status:0})
  await answer();await failed
  expect(send).toHaveBeenCalledTimes(2)
  const result={id:'original-task',revisionId:'revision',status:'QUEUED',title:'歌'}
  send.mockResolvedValueOnce(required({MUSIC:5})).mockResolvedValueOnce(Response.json(result))
  const resume=requestJson('app/works/work/generations','POST',body)
  await answer();await expect(resume).resolves.toEqual(result)
  expect(send.mock.calls.every(c=>c[1]?.body===JSON.stringify(body))).toBe(true)
})

it('does not accept a changed or expired quote silently',async()=>{
  const send=vi.fn<typeof fetch>().mockResolvedValueOnce(required({MUSIC:5}))
    .mockResolvedValueOnce(Response.json({code:'CREATION_QUOTE_STALE',message:'重新确认费用'},{status:409}))
  vi.stubGlobal('fetch',send)
  const pending=requestJson('app/works/work/generations','POST',body)
  const failed=expect(pending).rejects.toMatchObject({code:'CREATION_QUOTE_STALE'})
  await answer();await failed
  expect(send).toHaveBeenCalledTimes(2)
  const next='33333333-3333-4333-8333-333333333333'
  send.mockResolvedValueOnce(required({MUSIC:7},7,next)).mockResolvedValueOnce(Response.json({id:'task',revisionId:'revision',status:'QUEUED',title:'歌'}))
  const retry=requestJson('app/works/work/generations','POST',body)
  await flushPromises();expect(creationConfirmation.value?.total).toBe(7);expect(send).toHaveBeenCalledTimes(3)
  await answer();await retry
  expect(new Headers(send.mock.calls[3]![1]?.headers).get('X-Creation-Confirmation')).toBe(next)
})

it('keeps the focus inside the English dialog and restores focus after closing',async()=>{
  setLocale('en')
  const trigger=document.createElement('button');document.body.append(trigger);trigger.focus()
  const pending=confirmCreation({title:'Confirm creation',message:'Free',confirmLabel:'Generate'})
  await flushPromises()
  expect(buttons()[0]!.textContent).toBe('Not now')
  const dialog=document.querySelector('dialog')!
  expect(document.activeElement).toBe(dialog)
  dialog.dispatchEvent(new KeyboardEvent('keydown',{key:'Tab',bubbles:true,cancelable:true}))
  const close=document.querySelector<HTMLButtonElement>('.creation-confirm-close')!
  expect(document.activeElement).toBe(close)
  close.dispatchEvent(new KeyboardEvent('keydown',{key:'Tab',shiftKey:true,bubbles:true,cancelable:true}))
  expect(document.activeElement).toBe(buttons()[0])
  buttons()[0]!.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true,cancelable:true}))
  expect(await pending).toBe(false);await flushPromises();expect(document.activeElement).toBe(trigger)
})

it('shows a page overlay even without the HTML dialog API, without calling native confirm',async()=>{
  Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value:undefined})
  const pending=confirmCreation({title:'确认',message:'免费',confirmLabel:'继续'})
  await flushPromises()
  expect(document.querySelector('.creation-confirm-backdrop')).not.toBeNull()
  expect(document.querySelector('dialog')!.hasAttribute('open')).toBe(true)
  await answer();expect(await pending).toBe(true)
  expect(window.confirm).not.toHaveBeenCalled()
})

it.each([0,2])('shows the quoted lyrics price %s without calling a paid request free',async cost=>{
  const send=vi.fn<typeof fetch>().mockResolvedValue(required({LYRICS:cost}))
  vi.stubGlobal('fetch',send)
  const pending=requestJson('app/works/work/lyrics/generate','POST',body)
  const cancelled=expect(pending).rejects.toMatchObject({code:'CREATION_CANCELLED'})
  await flushPromises()
  expect(document.querySelector('h2')?.textContent).toBe('准备好写成歌词了吗？')
  expect(document.querySelector('.creation-confirm-amount strong')?.textContent).toBe(String(cost))
  expect(document.querySelector('.creation-confirm-items')).toBeNull()
  expect(buttons()[1]!.textContent).toBe(cost===0?'免费生成歌词':'确认并生成歌词')
  if(cost===0)expect(document.body.textContent).toContain('本次免费')
  else expect(document.body.textContent).not.toContain('本次免费')
  await answer(false);await cancelled
  expect(send).toHaveBeenCalledTimes(1)
})

it('keeps every quick creation line item while showing a single total',async()=>{
  const pending=confirmCreation({kind:'music',title:'确认生成音乐',message:'报价',confirmLabel:'开始生成音乐',items:[{label:'歌词生成',cost:2},{label:'歌曲生成',cost:5}],total:7})
  await flushPromises()
  expect(document.querySelector('h2')?.textContent).toBe('让这首歌，有自己的旋律')
  expect(document.querySelector('.creation-confirm-amount strong')?.textContent).toBe('7')
  expect(document.querySelector('.creation-confirm-items')?.textContent).toContain('歌词生成2 积分')
  expect(document.querySelector('.creation-confirm-items')?.textContent).toContain('歌曲生成5 积分')
  expect(buttons()[0]!.textContent).toBe('返回修改')
  expect(buttons()[1]!.textContent).toBe('确认并生成音乐')
  await answer();expect(await pending).toBe(true)
})

it('closes without approving when the close icon is clicked and preserves warning text',async()=>{
  const pending=confirmCreation({title:'确认生成歌词',message:'原请求结果仍未确认。',confirmLabel:'继续生成歌词'})
  await flushPromises()
  expect(document.querySelector('h2')?.textContent).toBe('确认生成歌词')
  expect(document.body.textContent).toContain('原请求结果仍未确认。')
  expect(document.querySelector('.creation-confirm-cost')).toBeNull()
  document.querySelector<HTMLButtonElement>('.creation-confirm-close')!.click()
  expect(await pending).toBe(false)
})
