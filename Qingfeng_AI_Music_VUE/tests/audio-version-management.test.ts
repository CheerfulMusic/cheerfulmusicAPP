// @vitest-environment jsdom
import {afterEach,beforeEach,expect,it,vi} from 'vitest'
import {createApp,h,nextTick,type App} from 'vue'
import AudioPanel from '../src/modules/works/components/AudioPanel.vue'
import type {AudioAsset} from '../src/modules/works/api/detail'
import type {Work} from '../src/modules/studio'
import type {Order, Platform} from '../src/modules/distribution/api'
const api=vi.hoisted(()=>({list:vi.fn(),selection:vi.fn(),select:vi.fn(),save:vi.fn(),remove:vi.fn(),close:vi.fn(),queue:vi.fn(),toggle:vi.fn(),orders:vi.fn(),publish:vi.fn(),finalize:vi.fn()}))
vi.mock('../src/modules/distribution/api',async original=>({
 ...await original<typeof import('../src/modules/distribution/api')>(),
 distributionFormal:true,distributionApi:{list:api.orders},
}))
vi.mock('../src/modules/works/api/detail',()=>({listAudio:api.list,saveAudioNote:api.save,deleteAudioVersion:api.remove,audioUrl:(w:string,a:string)=>`/audio/${w}/${a}`}))
vi.mock('../src/modules/works/api/section-edits',()=>({getAudioSelection:api.selection,selectAudio:api.select}))
vi.mock('../src/shared/identity/music-membership', async original => ({
 ...await original<typeof import('../src/shared/identity/music-membership')>(),
 memberMusicLocked: { value: true },
}))
vi.mock('../src/shared/player/store',()=>({usePlayer:()=>({setQueue:api.queue,toggle:api.toggle,close:api.close,tracks:[],updateTitles:vi.fn()})}))
const asset=(id:string,versionNumber:number):AudioAsset=>({id,versionNumber,note:'',noteVersion:0,workId:'work',origin:'GENERATED',contentType:'audio/mpeg',byteSize:12000,createdAt:'2026-11-18T00:00:00Z'})
const first=asset('a',1),second=asset('b',2),work={id:'work',title:'晚风'} as Work
let app:App|undefined
async function flush(){for(let i=0;i<12;i++)await nextTick()}
function mount(){
 app=createApp({render:()=>h(AudioPanel,{work,title:work.title,tasks:[],publicationKnown:true,onPublish:api.publish,onFinalize:api.finalize,canFinalize:()=>true,
  publicRelease:{id:'public-id',version:7,assetId:first.id,workId:work.id,title:work.title,coverId:null,onDiscover:true},
 })})
 app.component('RouterLink',{props:['to'],template:`<a :href="typeof to==='string'?to:to.name"
 :data-asset="to.query?.asset" :data-work="to.query?.work" :data-order="to.params?.id"><slot/></a>`})
 app.mount(document.body.appendChild(document.createElement('div')))
}
function row(id='a'){return document.querySelector<HTMLInputElement>(`input[value="${id}"]`)!.closest('article')!}
function button(text:string,root:ParentNode=document){return [...root.querySelectorAll<HTMLButtonElement>('button')].find(b=>b.textContent?.trim()===text)!}
beforeEach(()=>{vi.clearAllMocks();api.list.mockResolvedValue([second,first]);api.selection.mockResolvedValue({asset:second,version:3});api.remove.mockResolvedValue({deleted:true,assetId:'a'});api.orders.mockResolvedValue([]);vi.spyOn(window,'confirm').mockReturnValue(true)})
afterEach(()=>{app?.unmount();app=undefined;document.body.innerHTML='';vi.restoreAllMocks()})
it('lets a non-member play one generated version and immediately switch back to the other',async()=>{
 let finishFirst!:(selection:{asset:AudioAsset;version:number})=>void
 api.select.mockReturnValueOnce(new Promise(resolve=>{finishFirst=resolve})).mockResolvedValueOnce({asset:second,version:5})
 mount();await flush()
 button('试听',row()).click();await flush()
 expect(api.toggle).toHaveBeenCalledWith(expect.objectContaining({id:'a'}))
 expect(api.select).toHaveBeenNthCalledWith(1,'work','a',3)

 button('试听',row('b')).click();await flush()
 expect(api.toggle).toHaveBeenCalledWith(expect.objectContaining({id:'b'}))
 expect(api.select).toHaveBeenCalledTimes(1)
 finishFirst({asset:first,version:4});await flush()
 expect(api.select).toHaveBeenNthCalledWith(2,'work','b',4)
 expect(row('b').textContent).toContain('当前选中')

 api.select.mockResolvedValueOnce({asset:first,version:6})
 row().querySelector('input')!.click();await flush()
 expect(api.select).toHaveBeenNthCalledWith(3,'work','a',5)
 expect(row().textContent).toContain('当前选中')
})

it('saves a private per-version note and renders the saved text after remount',async()=>{
 api.save.mockResolvedValue({...first,note:'婚礼入场用',noteVersion:1});mount();await flush();button('添加备注',row()).click();await flush()
 const textarea=row().querySelector('textarea')!;textarea.value='婚礼入场用';textarea.dispatchEvent(new Event('input'));button('保存备注',row()).click();await flush()
 expect(api.save).toHaveBeenCalledWith('work','a','婚礼入场用',0);expect(row().textContent).toContain('婚礼入场用');expect(api.select).not.toHaveBeenCalled()
 app!.unmount();app=undefined;document.body.innerHTML='';api.list.mockResolvedValue([second,{...first,note:'婚礼入场用',noteVersion:1}]);mount();await flush();expect(row().textContent).toContain('婚礼入场用')
})

it('replaces public actions with finalization only on versions still in draft',async()=>{
 const draft={...second,finalizationRequired:true}
 api.list.mockResolvedValue([draft,{...first,finalizationRequired:true,finalizedTitle:'已锁定歌名'}])
 api.selection.mockResolvedValue({asset:draft,version:3})
 mount();await flush()
 expect(row('b').textContent).toContain('待定稿')
 expect(button('替换广场版本',row('b'))).toBeUndefined()
 expect(row('b').querySelector('a[data-asset="b"]')).toBeNull()
 button('确认定稿',row('b')).click()
 expect(api.finalize).toHaveBeenCalledExactlyOnceWith(draft)
 expect(row().textContent).toContain('已定稿')
 expect(row().textContent).toContain('已锁定歌名 · 版本 1')
 expect(row().querySelector('a[data-asset="a"]')).toBeTruthy()
})
it('retains unsaved text on save failure and cancels without a request',async()=>{
 api.save.mockRejectedValue(new Error('备注已修改，请刷新'));mount();await flush();button('添加备注',row()).click();await flush();const textarea=row().querySelector('textarea')!;textarea.value='保留这句';textarea.dispatchEvent(new Event('input'));button('保存备注',row()).click();await flush()
 expect(row().querySelector('textarea')!.value).toBe('保留这句');expect(row().textContent).toContain('备注已修改');button('取消',row()).click();await flush();expect(row().querySelector('textarea')).toBeNull();expect(api.save).toHaveBeenCalledTimes(1)
})
it('does not delete a selected version or a cancelled deletion',async()=>{
 mount();await flush();button('删除',row('b')).click();await flush();expect(api.remove).not.toHaveBeenCalled();expect(document.body.textContent).toContain('请先切换')
 vi.mocked(window.confirm).mockReturnValue(false);button('删除',row()).click();await flush();expect(api.remove).not.toHaveBeenCalled()
})
it('removes only the confirmed version and keeps remaining version numbers',async()=>{
 mount();await flush();button('删除',row()).click();await flush();expect(api.remove).toHaveBeenCalledWith('work','a');expect(document.querySelector('input[value="a"]')).toBeNull();expect(row('b').textContent).toContain('版本 2');expect(api.queue).toHaveBeenCalledWith([],false)
})
it('keeps the row and note when deletion is rejected by the server',async()=>{
 api.remove.mockRejectedValue(new Error('此版本已发布，请先更换公开版本或设为私密。'));api.list.mockResolvedValue([second,{...first,note:'公开的版本'}]);mount();await flush();button('删除',row()).click();await flush();expect(row().textContent).toContain('公开的版本');expect(document.body.textContent).toContain('此版本已发布');expect(api.queue).not.toHaveBeenCalled()
})
it('prevents repeat deletion while the request is pending',async()=>{
 let done!:(v:unknown)=>void;api.remove.mockReturnValue(new Promise(resolve=>done=resolve));mount();await flush();button('删除',row()).click();await flush();expect(row().querySelector<HTMLButtonElement>('.audio-delete')!.disabled).toBe(true);expect(row('b').querySelector<HTMLInputElement>('input')!.disabled).toBe(true);done({deleted:true,assetId:'a'});await flush();expect(api.remove).toHaveBeenCalledTimes(1)
})

it('tracks selected, Discover and individual platform statuses by recording across order pages',async()=>{
 const platform=(id:string,progress:Platform['progress']):Platform=>({id,progress,priceMinor:5000,note:null,url:null})
 const order=(id:string,asset:AudioAsset,platforms:Platform[],review:Order['review']='APPROVED')=>({
  id,recording:{workId:asset.workId,assetId:asset.id},payment:'PAID',review,platforms,
 })
 api.orders.mockImplementation(async page=>page===0 ? [
  order('review',second,[platform('spotify','WAITING_REVIEW')],'SUBMITTED'),
  order('retry',first,[platform('spotify','WAITING_REVIEW')],'SUBMITTED'),
  ...Array.from({length:18},(_,index)=>order('other-'+index,{...first,workId:'other'},[platform('tiktok','LIVE')])),
 ] : [order('published',first,[platform('spotify','LIVE'),platform('apple','DELIVERED')])])
 mount();await flush()
 expect(api.orders.mock.calls.map(([page])=>page)).toEqual([0,1])
 expect(row('b').textContent).toContain('当前选中')
 expect(row('b').textContent).toContain('未发布到广场')
 expect(row('b').textContent).toContain('Spotify · 待人工审核')
 expect(row().textContent).toContain('广场展示中')
 expect(row().textContent).toContain('Spotify · 已上线')
 expect(row().textContent).toContain('Apple Music · 已送平台')
 expect(row().textContent).not.toContain('TikTok')
 expect(row().querySelector('a[data-order="published"]')).toBeTruthy()
 expect(row().querySelector('a[data-asset="a"]')?.getAttribute('data-work')).toBe('work')
 expect(row('b').querySelector('a[data-asset="b"]')?.getAttribute('data-work')).toBe('work')
 button('替换广场版本',row('b')).click()
 expect(api.publish).toHaveBeenCalledExactlyOnceWith(second)
 expect(api.select).not.toHaveBeenCalled()
})
