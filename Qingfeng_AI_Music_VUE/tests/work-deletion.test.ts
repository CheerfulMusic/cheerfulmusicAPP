// @vitest-environment jsdom
import {afterEach,beforeEach,expect,it,vi} from 'vitest'
import {createApp,h,nextTick,type App} from 'vue'
import WorkLibraryPage from '../src/modules/works/pages/WorkLibraryPage.vue'
import {deleteWork} from '../src/modules/works/api/works'
import {requestJson,resetCreatorSession} from '../src/shared/http/api-client'
const player=vi.hoisted(()=>({current:null as null|{audio:string},stopSegment:vi.fn(),reset:vi.fn(),setQueue:vi.fn(),toggle:vi.fn(),updateCover:vi.fn(),playing:false}))
vi.mock('../src/shared/player/store',()=>({usePlayer:()=>player}))
const work={id:'11111111-1111-4111-8111-111111111111',version:0,recipient:'',occasion:'',story:'晚风里的故事',message:'',style:'民谣',title:'我的歌',vocalGender:'AUTO',createdAt:'2026-11-10T00:00:00Z',updatedAt:'2026-11-10T00:00:00Z'}
const row={work,status:'LYRICS_DRAFT',audioId:null,audioOrigin:null,songTitle:null,coverId:null}
const reply=(value:unknown,status=200)=>new Response(JSON.stringify(value),{status})
let app:App|undefined,list:unknown[],deleteResult:()=>Promise<Response>,listReads:number,deleted:number
const flush=async()=>{for(let i=0;i<10;i++){await nextTick();await new Promise(r=>setTimeout(r,0))}}
function mount(){app=createApp({render:()=>h(WorkLibraryPage)});app.component('RouterLink',{props:['to'],template:'<a :href="to"><slot/></a>'});app.mount(document.body.appendChild(document.createElement('div')))}
function button(label:string){const value=[...document.querySelectorAll<HTMLButtonElement>('button')].find(b=>b.textContent?.trim()===label);expect(value).toBeTruthy();return value!}
async function ask(){button('删除作品').click();await flush()}
beforeEach(()=>{
 vi.clearAllMocks();resetCreatorSession();localStorage.clear();sessionStorage.clear();player.current=null;list=[row];listReads=0;deleted=0
 Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value(){this.open=true}})
 Object.defineProperty(HTMLDialogElement.prototype,'close',{configurable:true,value(){this.open=false}})
 deleteResult=async()=>{list=[];return reply({deleted:true})}
 vi.stubGlobal('fetch',vi.fn(async(input:string,options?:RequestInit)=>{
  const path=String(input),method=options?.method||'GET'
  if(path.endsWith('/csrf'))return reply({token:'csrf'})
  if(path.endsWith('/session'))return reply({creatorId:'owner'})
  if(path.includes('/works/library')){listReads++;return reply(list)}
  if(method==='DELETE'){deleted++;return deleteResult()}
  throw new Error('Unexpected request '+path)
 }))
})
afterEach(()=>{app?.unmount();app=undefined;document.body.innerHTML='';vi.unstubAllGlobals();resetCreatorSession();vi.restoreAllMocks()})
it('filters lyric drafts and songs that can continue creation into separate tabs',async()=>{
 const statuses=[
  ['LYRICS_DRAFT','待完善歌词的作品'],
  ['READY_TO_GENERATE','歌词已准备好的作品'],
  ['GENERATION_FAILED','可以重试的作品'],
  ['GENERATING','生成中的作品'],
  ['CHECKING','核对中的作品'],
  ['COMPLETED','已完成的作品'],
 ]
 list=statuses.map(([status,title])=>({...row,status,work:{...work,id:status,title}}))
 mount();await flush()
 const titles=()=>[...document.querySelectorAll('.library-song h2')].map(element=>element.textContent)
 expect(titles()).toEqual(statuses.map(([,title])=>title))

 button('草稿').click();await nextTick()
 expect(titles()).toEqual(['待完善歌词的作品'])
 expect(document.querySelector('.work-status')?.textContent).toBe('草稿')
 expect(document.querySelector('.library-work-actions a')?.textContent).toBe('完善歌词')

 const ready=button('待生成')
 ready.click();await nextTick()
 expect(ready.getAttribute('aria-pressed')).toBe('true')
 expect(titles()).toEqual(['歌词已准备好的作品','可以重试的作品'])
 expect([...document.querySelectorAll('.library-work-actions a')].map(link=>link.textContent)).toEqual(['继续制作','继续制作'])
 expect(document.querySelector('.work-status')?.textContent).toBe('待生成')

 button('全部作品').click();await nextTick()
 expect(titles()).toHaveLength(statuses.length)
 expect(document.querySelector('.work-status.generating')?.textContent).toBe('生成中')
})

it('groups playable unfinalized recordings with drafts and keeps them out of the ready and completed tabs',async()=>{
 const ready={...row,status:'READY_TO_GENERATE',work:{...work,title:'等着生成'}}
 const generated=(id:string,title:string,awaitingFinalization:boolean)=>({
  ...row,work:{...work,id,title},status:'COMPLETED',audioId:id+'-audio',
  audioOrigin:'GENERATED',awaitingFinalization,
 })
 const unfinalized=generated('unfinalized','等着定稿',true)
 list=[ready,unfinalized,generated('finalized','定稿完成',false)]
 mount();await flush()
 button('草稿').click();await nextTick()
 const card=document.querySelector('.library-song')!
 expect(card.querySelector('h2')?.textContent).toBe('等着定稿')
 expect(card.querySelector('.work-status')?.textContent).toBe('待定稿')
 expect(card.querySelector('a')?.textContent).toBe('试听与定稿')
 expect(card.querySelector<HTMLButtonElement>('button.library-publish')?.disabled).toBe(true)
 expect(card.querySelector('.library-play')).toBeTruthy()
 expect(vi.mocked(fetch).mock.calls.some(([path])=>String(path).includes('/audio/selection'))).toBe(false)

 button('待生成').click();await nextTick()
 expect(document.querySelector('.library-song h2')?.textContent).toBe('等着生成')
 expect(document.querySelector('.library-song a')?.textContent).toBe('继续制作')
 button('已完成').click();await nextTick()
 expect(document.querySelector('.library-song h2')?.textContent).toBe('定稿完成')
})

it('uses the selected recording for draft classification when the older library API lacks the field',async()=>{
 list=[{...row,status:'COMPLETED',audioId:'selected-audio',audioOrigin:'GENERATED'}]
 const original=vi.mocked(fetch).getMockImplementation()!
 vi.mocked(fetch).mockImplementation((input,options)=>String(input).endsWith('/audio/selection')
  ? Promise.resolve(reply({assetId:'selected-audio',version:1,asset:{
   id:'selected-audio',workId:work.id,origin:'GENERATED',contentType:'audio/mpeg',byteSize:128,
   createdAt:work.createdAt,finalizationRequired:true,finalizedTitle:null,
  }})) : original(input,options))
 mount();await flush()
 button('草稿').click();await nextTick()
 expect(document.querySelector('.library-song h2')?.textContent).toBe(work.title)
 expect(document.querySelector('.work-status')?.textContent).toBe('待定稿')
})

it('accepts the current confirmation response and sends the completion acknowledgment',async()=>{
 await expect(deleteWork(work.id,true)).resolves.toEqual({deleted:true});expect(deleted).toBe(1)
 expect(vi.mocked(fetch).mock.calls.at(-1)?.[0]).toContain('acknowledgeCompleted=true')
})
it('accepts a complete legacy deleted work with matching id and normalizes the result',async()=>{
 deleteResult=async()=>reply(work);await expect(deleteWork(work.id)).resolves.toEqual({deleted:true});expect(deleted).toBe(1)
})
it('rejects a legacy work with another id and incomplete, empty or arbitrary success payloads',async()=>{
 for(const value of [{...work,id:'another'}, {}, {id:work.id}, {success:true}, {deleted:false}]){
  deleteResult=async()=>reply(value);await expect(deleteWork(work.id)).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 }
})
it('never turns an unrelated 404 into deletion success in the API client',async()=>{
 vi.stubGlobal('fetch',vi.fn(async()=>reply({code:'WORK_NOT_FOUND',message:'作品不存在或你无权访问'},404)))
 await expect(requestJson('app/works/'+work.id,'DELETE')).rejects.toMatchObject({status:404,code:'WORK_NOT_FOUND'})
})
it('closes the dialog after legacy 200 instead of showing an error and deleting twice',async()=>{
 deleteResult=async()=>{list=[];return reply(work)};mount();await flush();await ask();button('确认删除').click();await flush()
 expect(deleted).toBe(1);expect(document.querySelector<HTMLDialogElement>('dialog[aria-labelledby="work-delete-title"]')?.open).toBe(false);expect(document.querySelector('.library-song')).toBeNull();expect(document.body.textContent).toContain('作品已删除')
})
it('refreshes and removes an expired card after 404 without claiming a new deletion',async()=>{
 deleteResult=async()=>{list=[];return reply({code:'WORK_NOT_FOUND',message:'作品不存在或你无权访问'},404)};mount();await flush();await ask();button('确认删除').click();await flush()
 expect(document.querySelector('.library-song')).toBeNull();expect(document.querySelector<HTMLDialogElement>('dialog[aria-labelledby="work-delete-title"]')?.open).toBe(false);expect(document.body.textContent).toContain('作品已不在当前列表中');expect(listReads).toBe(2)
})
it('retains the error if a 404 work is still returned by the list',async()=>{
 deleteResult=async()=>reply({code:'WORK_NOT_FOUND',message:'作品不存在或你无权访问'},404);mount();await flush();await ask();button('确认删除').click();await flush()
 expect(document.querySelector('.library-song')).not.toBeNull();expect(document.querySelector<HTMLDialogElement>('dialog[aria-labelledby="work-delete-title"]')?.open).toBe(true);expect(document.querySelector('.work-delete-dialog .notice')?.textContent).toContain('作品不存在或你无权访问')
})
it('preserves the card and confirmation dialog when deletion fails with 500',async()=>{
 deleteResult=async()=>reply({message:'server error'},500);mount();await flush();await ask();button('确认删除').click();await flush()
 expect(document.querySelector('.library-song')).not.toBeNull();expect(document.querySelector<HTMLDialogElement>('dialog[aria-labelledby="work-delete-title"]')?.open).toBe(true);expect(deleted).toBe(1)
})
it('shows the completed-song warning before sending explicit acknowledgment',async()=>{
 list=[{...row,status:'COMPLETED',audioId:'audio-a',audioOrigin:'GENERATED'}];mount();await flush();await ask()
 expect(deleted).toBe(0);expect(document.querySelector('.delete-warning')?.textContent).toContain('请先下载');button('确认删除').click();await flush()
 expect(vi.mocked(fetch).mock.calls.some(([path,init])=>String(path).includes('acknowledgeCompleted=true')&&init?.method==='DELETE')).toBe(true)
})
it('does not remove the new account data when identity changes during deletion',async()=>{
 let finish!:(value:Response)=>void;deleteResult=()=>new Promise(r=>finish=r);mount();await flush();await ask();button('确认删除').click();await flush()
 list=[{...row,work:{...work,id:'new-account-work',title:'另一个账号的歌'}}];window.dispatchEvent(new Event('qingfeng:identity-changed'));await flush();finish(reply(work));await flush()
 expect(document.body.textContent).toContain('另一个账号的歌');expect(document.body.textContent).not.toContain('作品已删除')
})

it('offers completed MV playback directly and clears the player on close',async()=>{
 list=[{...row,videoId:'12345678-1234-1234-1234-123456789012',videoState:'READY'}]
 const original=vi.mocked(fetch).getMockImplementation()!
 vi.mocked(fetch).mockImplementation(async(input,options)=>String(input).includes('/music-videos/')?reply({id:'12345678-1234-1234-1234-123456789012',state:'READY',shots:[]}):original(input,options))
 mount();await flush();button('播放 MV').click();await flush()
 expect(player.stopSegment).toHaveBeenCalledWith(true)
 expect(document.querySelector('video')?.getAttribute('src')).toContain('/music-videos/12345678-1234-1234-1234-123456789012/content')
 button('关闭').click();await flush();expect(document.querySelector('video')).toBeNull()
})
it('offers progress rather than playback for unfinished MV tasks',async()=>{
 list=[{...row,videoId:'12345678-1234-1234-1234-123456789012',videoState:'RUNNING'}]
 mount();await flush();expect(button('查看 MV 进度')).toBeTruthy()
 expect([...document.querySelectorAll('button')].some(b=>b.textContent==='播放 MV')).toBe(false)
})

it('uses the Discover cover for the matching published audio and restores the work cover after withdrawal',async()=>{
 const published={id:'0485811c-0297-4513-9fb1-75f981af8707',version:1,title:'Gravity',workId:work.id,assetId:'audio-a',coverId:'release-cover',onDiscover:true}
 const profile={publicId:'artist',stageName:'Artist',tagline:'',avatarKey:null,coverKey:null,featuredReleaseId:null,published:true,songs:[published]}
 list=[{...row,status:'COMPLETED',audioId:'audio-a',audioOrigin:'GENERATED',coverId:'work-cover'}]
 const original=vi.mocked(fetch).getMockImplementation()!
 vi.mocked(fetch).mockImplementation(async(input,options)=>String(input).endsWith('/app/artist-profile')?reply(profile):original(input,options))
 const cover=()=>document.querySelector('.library-art img')?.getAttribute('src')
 mount();await flush()
 expect(cover()).toContain('cover-23.webp')
 document.querySelector<HTMLButtonElement>('.library-play')!.click()
 expect(player.toggle).toHaveBeenLastCalledWith(expect.objectContaining({id:'audio-a',cover:cover()}))
 published.assetId='older-audio'
 button('刷新作品').click();await flush()
 expect(cover()).toContain('/covers/work-cover')
 published.assetId='audio-a'
 published.id='release-without-editorial-art'
 button('刷新作品').click();await flush()
 expect(cover()).toContain('/covers/release-cover')
 published.onDiscover=false
 button('刷新作品').click();await flush()
 expect(cover()).toContain('/covers/work-cover')
 expect(player.updateCover).toHaveBeenLastCalledWith('audio-a',cover())
})

it('opens the share dialog on the library and keeps the recording shown on the clicked card', async () => {
 const recording = { id: 'card-recording', workId: work.id, origin: 'GENERATED', contentType: 'audio/mpeg',
  byteSize: 128, createdAt: work.createdAt }
 list = [{ ...row, status: 'COMPLETED', audioId: recording.id, audioOrigin: 'GENERATED', awaitingFinalization: false }]
 let finishSelection!: (result: Response) => void
 const selection = new Promise<Response>(resolve => { finishSelection = resolve })
 const selectedElsewhere = { ...recording, id: 'selected-elsewhere' }
 const songId = 'A'.repeat(43)
 const expiresAt = '2099-01-01T00:00:00Z'
 let shareCreated = false
 const original = vi.mocked(fetch).getMockImplementation()!
 vi.mocked(fetch).mockImplementation(async (input, options) => {
  const path = String(input)
  if (path.endsWith('/audio/selection')) return selection
  if (path.endsWith('/audio')) return reply([selectedElsewhere, recording])
  if (path.endsWith('/covers')) return reply({ version: 0, currentCoverId: null, assets: [], edits: [], aiAvailable: false })
  if (path.endsWith('/shares/' + recording.id)) return reply(shareCreated ? {
   status: 'SHAREABLE', views: 0, plays: 0,
   card: { songId, title: work.title, lyrics: '', hasCover: false, expiresAt },
  } : { status: 'PRIVATE', card: null, views: 0, plays: 0 })
  if (path.endsWith('/shares') && options?.method === 'POST') {
   shareCreated = true
   return reply({ id: 'share-id', token: songId, songId, expiresAt })
  }
  return original(input, options)
 })
 mount()
 await flush()
 const opener = button('试听与分享')
 const locationBefore = window.location.href
 opener.click()
 await flush()
 expect(document.querySelector<HTMLDialogElement>('.song-share-dialog')?.open).toBe(true)
 expect(window.location.href).toBe(locationBefore)
 expect(document.querySelector('.library-song-title')?.getAttribute('href')).toBe('/works/' + work.id)
 finishSelection(reply({ assetId: selectedElsewhere.id, version: 1, asset: selectedElsewhere }))
 await flush()
 expect(document.querySelectorAll('.international-share-channels > :is(a, button)')).toHaveLength(8)
 expect([...document.querySelectorAll('button')].some(button => button.textContent?.trim() === '启用公开试听')).toBe(false)
 const shares = vi.mocked(fetch).mock.calls.filter(([path]) => /\/shares(?:\/|$)/.test(String(path)))
 expect(shares.map(([path, init]) => [String(path).split('/').at(-1), init?.method])).toEqual([
  [recording.id, 'GET'], ['shares', 'POST'], [recording.id, 'GET'],
 ])
 expect(JSON.parse(String(shares[1]?.[1]?.body))).toMatchObject({ assetId: recording.id, publicSong: true })
 document.querySelector<HTMLButtonElement>('.international-share-header button.international-round-control')!.click()
 await flush()
 expect(document.querySelector('.song-share-dialog')).toBeNull()
 expect(document.activeElement).toBe(opener)
})

it('discards an unfinished library share when the account changes', async () => {
 const recording = { id: 'account-recording', workId: work.id, origin: 'GENERATED', contentType: 'audio/mpeg',
  byteSize: 128, createdAt: work.createdAt }
 list = [{ ...row, status: 'COMPLETED', audioId: recording.id, audioOrigin: 'GENERATED', awaitingFinalization: false }]
 let finishSelection!: (result: Response) => void
 const selection = new Promise<Response>(resolve => { finishSelection = resolve })
 const original = vi.mocked(fetch).getMockImplementation()!
 vi.mocked(fetch).mockImplementation(async (input, options) => {
  const path = String(input)
  if (path.endsWith('/audio/selection')) return selection
  if (path.endsWith('/covers')) return reply({ version: 0, currentCoverId: null, assets: [], edits: [], aiAvailable: false })
  return original(input, options)
 })
 mount()
 await flush()
 button('试听与分享').click()
 await flush()
 expect(document.querySelector<HTMLDialogElement>('.song-share-dialog')?.open).toBe(true)
 list = []
 window.dispatchEvent(new Event('qingfeng:identity-changed'))
 finishSelection(reply({ assetId: recording.id, version: 1, asset: recording }))
 await flush()
 expect(document.querySelector('.song-share-dialog')).toBeNull()
 expect(vi.mocked(fetch).mock.calls.some(([path]) => /\/shares(?:\/|$)/.test(String(path)))).toBe(false)
})
