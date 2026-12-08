// @vitest-environment jsdom
import {afterEach,beforeEach,expect,it,vi} from 'vitest'
import {createApp,nextTick,reactive,type App} from 'vue'
import WorkDetailPage from '../src/modules/works/pages/WorkDetailPage.vue'
import type {AudioAsset,Revision} from '../src/modules/works/api/detail'
const api=vi.hoisted(()=>({
 work:vi.fn(),tasks:vi.fn(),system:vi.fn(),quick:vi.fn(),audio:vi.fn(),selection:vi.fn(),usage:vi.fn(),revision:vi.fn(),
 push:vi.fn(),replace:vi.fn(),paid:vi.fn(),retryArchive:vi.fn(),preflight:vi.fn(),prepareLyrics:vi.fn(),audioReference:vi.fn(),
 publication:vi.fn(),publish:vi.fn(),makePrivate:vi.fn(),covers:vi.fn(),restoreRemake:vi.fn(),finalize:vi.fn(),finalizeAndPublish:vi.fn(),intent:vi.fn(),reviews:vi.fn(),saveRevision:vi.fn(),lyricsReady:false,lyricsNeedSave:false,authenticated:false,
 route:{params:{id:'work-a'},query:{}} as {params:{id:string};query:Record<string,string|undefined>},
}))
vi.mock('vue-router',()=>({useRoute:()=>reactive(api.route),useRouter:()=>({push:api.push,replace:api.replace}),onBeforeRouteLeave:vi.fn(),onBeforeRouteUpdate:vi.fn()}))
vi.mock('../src/modules/studio',()=>({loadWork:api.work}))
vi.mock('../src/shared/http/system',()=>({getSystemInfo:api.system}))
vi.mock('../src/modules/artist/api/artist',async original=>({...await original<typeof import('../src/modules/artist/api/artist')>(),getSongPublication:api.publication,publishSongEverywhere:api.publish,makeSongPrivate:api.makePrivate}))
vi.mock('../src/shared/identity/account-state',()=>({accountState:{get value(){return {authenticated:api.authenticated}}}}))
vi.mock('../src/shared/http/api-client',async original=>({...await original<typeof import('../src/shared/http/api-client')>(),currentCreatorId:()=> 'fixture-owner'}))
vi.mock('../src/modules/works/api/detail',async original=>({...await original<typeof import('../src/modules/works/api/detail')>(),listTasks:api.tasks,listAudio:api.audio,getUsage:api.usage,getRevision:api.revision,submitTask:api.paid,retryTaskArchive:api.retryArchive,preflightGeneration:api.preflight,audioReferenceAvailable:api.audioReference,finalizeAudioVersion:api.finalize,finalizeAndPublishAudio:api.finalizeAndPublish,getFinalizationPublication:api.intent,saveRevision:api.saveRevision}))
vi.mock('../src/shared/http/image-reviews',async original=>({...await original<typeof import('../src/shared/http/image-reviews')>(),getImageReviews:api.reviews}))
vi.mock('../src/modules/works/model/remake-settings',()=>({restoreRemakeSettings:api.restoreRemake}))
vi.mock('../src/modules/works/api/section-edits',()=>({getAudioSelection:api.selection,selectAudio:api.paid}))
vi.mock('../src/modules/works/api/covers',()=>({loadCovers:api.covers,coverUrl:(_work:string,id?:string)=>id?`/covers/${id}`:undefined}))
vi.mock('../src/shared/player/store',()=>({usePlayer:()=>({current:null,tracks:[],setQueue:vi.fn(),toggle:vi.fn(),updateTitles:vi.fn()})}))
vi.mock('../src/modules/studio/components/QuickCreationProgress.vue',async()=>{
 const {defineComponent,h,ref,onMounted}=await import('vue')
 return {default:defineComponent({emits:['busy','resolved','checked'],setup(_,ctx){const message=ref('正在核对创作进度');onMounted(async()=>{try{const result=await api.quick();message.value=result?'正在制作音乐':'';ctx.emit('busy',!!result);ctx.emit('resolved',result);ctx.emit('checked',true)}catch{message.value='进度暂时无法读取';ctx.emit('checked',false)}});return()=>h('section',{class:'quick-progress'},message.value) }})}
})
vi.mock('../src/modules/works/components/SongResult.vue',()=>({default:{
 props:['title','asset','cover','publicationLabel','publicationAction','publicationBusy','publicationBlocked','publicationNotice','publicationFailure','canReplacePublication','finalizeReady','hasContinuation','canRename'],
 emits:['publish','regenerate','replacePublication','finalize','unsaved','titleReviewed'],
 template:`<section id="song-result">
  <img v-if="cover" :src="cover" alt="歌曲封面"><h2>{{title}}</h2><button>试听歌曲</button>
  <p>{{ publicationLabel }}</p><button class="publish-result" :disabled="publicationBusy || (publicationAction !== '设为私密' && publicationBlocked)" @click="$emit('publish')">{{ publicationAction }}</button>
  <p v-if="publicationNotice" class="publication-feedback" :role="publicationFailure ? 'alert' : 'status'">{{ publicationNotice }}</p>
  <button v-if="canReplacePublication" class="replace-publication" @click="$emit('replacePublication')">发布当前版本</button>
  <button v-if="asset.finalizationRequired && !asset.finalizedTitle" class="finalize-result" :disabled="!finalizeReady" @click="$emit('finalize')">确认定稿</button>
  <button class="regenerate-result" @click="$emit('regenerate')">调整音乐</button>
  <button v-if="canRename" class="rename-result">修改歌名</button>
  <button class="title-reviewed" @click="$emit('titleReviewed',asset.id)">审核通过</button>
 </section>`,
}}))
vi.mock('../src/modules/works/components/LyricsPanel.vue',async()=>{
 const {defineComponent}=await import('vue')
 return {default:defineComponent({
  emits:['ready'],mounted(){this.$emit('ready',api.lyricsReady)},
  setup:()=>({needsSave:api.lyricsNeedSave,prepareForGeneration:api.prepareLyrics}),
  template:'<div class="test-lyrics">歌词草稿</div>',
 })}
})
vi.mock('../src/modules/works/components/SectionEditor.vue',()=>({default:{template:'<div/>'}}))
vi.mock('../src/modules/works/components/SharePanel.vue',()=>({default:{template:'<div/>'}}))
vi.mock('../src/modules/works/components/MusicSettingsSnapshot.vue',()=>({default:{template:'<div/>'}}))
vi.mock('../src/modules/works/components/MusicGenerationDialog.vue',()=>({default:{template:'<div/>'}}))
vi.mock('../src/modules/works/components/MusicSettingsPanel.vue',()=>({default:{
 props:['continuation'],emits:['apply','close','draftChange'],
 template:`<div>
  <button class="apply-remake" @click="$emit('apply',{expectedVersion:1,preferences:{},lyrics:continuation?.lyrics})">生成新版本</button>
  <textarea v-if="continuation" class="test-continuation" :value="continuation.lyrics" @input="$emit('draftChange',{lyrics:$event.target.value})"></textarea>
  <button class="close-remake" @click="$emit('close')">关闭</button>
 </div>`,
}}))
const audio:AudioAsset={id:'audio-a',workId:'work-a',origin:'GENERATED',contentType:'audio/mpeg',byteSize:1000,createdAt:'2026-11-10T00:00:00Z'}
const confirmed = {id:'lyrics-a',workVersion:1,title:'晚风把今天吹成一首歌',lyrics:'我的歌词',confirmed:true} as Revision
const privateState = {profileReady:true,published:false,publicationPending:false,song:null}
function deferred<T>(){let resolve!:(v:T)=>void,reject!:(e:Error)=>void;const promise=new Promise<T>((a,b)=>{resolve=a;reject=b});return {promise,resolve,reject}}
async function flush(){for(let i=0;i<20;i++)await nextTick()}
let app:App|undefined
function mount(){app=createApp(WorkDetailPage);app.component('RouterLink',{props:['to'],template:'<a :href="to"><slot/></a>'});app.mount(document.body.appendChild(document.createElement('div')))}
function visible(selector:string){const el=document.querySelector<HTMLElement>(selector);if(!el)return false;for(let p:HTMLElement|null=el;p;p=p.parentElement){if(p.style.display==='none')return false}return true}
beforeEach(()=>{
 vi.clearAllMocks();localStorage.clear();sessionStorage.clear();api.route.params.id='work-a';api.route.query={};api.lyricsReady=false;api.lyricsNeedSave=false;api.authenticated=false
 Object.defineProperty(HTMLDialogElement.prototype,'showModal',{configurable:true,value(){this.open=true}})
 Object.defineProperty(HTMLDialogElement.prototype,'close',{configurable:true,value(){this.open=false;this.dispatchEvent(new Event('close'))}})
 api.covers.mockRejectedValue(new Error('offline'))
 api.publication.mockResolvedValue(privateState)
 api.makePrivate.mockResolvedValue(privateState)
 api.intent.mockResolvedValue(null)
 api.reviews.mockResolvedValue([])
 api.preflight.mockResolvedValue({notice:''})
 api.prepareLyrics.mockResolvedValue(confirmed)
 api.paid.mockResolvedValue({id:'new-task',status:'QUEUED'})
 api.audioReference.mockResolvedValue(false)
 api.work.mockImplementation(async(id:string)=>({id,version:1,title:'晚风把今天吹成一首歌',style:'流行',story:'我的故事',recipient:'',vocalGender:'AUTO',message:''}));api.tasks.mockResolvedValue([]);api.system.mockResolvedValue({capabilities:{musicGeneration:true}});api.quick.mockResolvedValue(null);api.audio.mockResolvedValue([audio]);api.selection.mockResolvedValue({asset:audio,version:1});api.usage.mockResolvedValue({music:{dailyUnlimited:true}});api.revision.mockResolvedValue(null)
})
afterEach(()=>{app?.unmount();app=undefined;document.body.innerHTML='';vi.restoreAllMocks();vi.useRealTimers()})
it.each([{mode:'custom'},{revision:'photo-lyrics',language:'zh-CN'}])('loads the first playable version before archive completion on work detail %j',async query=>{
 vi.useFakeTimers()
 api.route.query=query
 api.tasks.mockResolvedValue([{id:'task-a',status:'SAVING'}])
 api.audio.mockResolvedValue([])
 api.selection.mockResolvedValue({asset:null,version:0})
 mount();await flush()
 expect(visible('#song-result')).toBe(false)
 const first={...audio,generationTaskId:'task-a'}
 api.audio.mockResolvedValue([first])
 api.selection.mockResolvedValue({asset:first,version:1})
 api.tasks.mockResolvedValue([{id:'task-a',status:'SAVING',previewAssetId:first.id,errorCode:'AUDIO_ARCHIVE_FAILED'}])
 await vi.advanceTimersByTimeAsync(1999);await flush()
 expect(visible('#song-result')).toBe(false)
 await vi.advanceTimersByTimeAsync(1);await flush()
 expect(visible('#song-result')).toBe(true)
 expect(document.body.textContent).toContain('首版可试听，正在恢复保存其余版本')
 expect(document.body.textContent).not.toContain('仅重试保存音频')
 api.tasks.mockResolvedValue([{id:'task-a',status:'FAILED',previewAssetId:first.id,errorCode:'AUDIO_ARCHIVE_FAILED'}])
 await vi.advanceTimersByTimeAsync(2000);await flush()
 expect(visible('#song-result')).toBe(true)
 const retry=[...document.querySelectorAll('button')].find(b=>b.textContent?.trim()==='仅重试保存音频')!
 api.retryArchive.mockResolvedValue(undefined)
 retry.click();retry.click();await flush()
 expect(api.retryArchive).toHaveBeenCalledExactlyOnceWith('work-a','task-a')
 expect(api.paid).not.toHaveBeenCalled()
})
it.each([
 ['照片创作', '潮声里的晚安'],
 ['我改的歌名', '我改的歌名'],
])('displays the correct song title for a photo work saved as %s', async (workTitle, expected) => {
 const work = await api.work('work-a')
 api.work.mockResolvedValue({ ...work, title: workTitle })
 api.tasks.mockResolvedValue([{ id: 'photo-task', status: 'SUCCEEDED', assetId: audio.id, title: '潮声里的晚安' }])
 mount(); await flush()
 expect(document.querySelector('#song-result h2')?.textContent).toBe(expected)
})

it('refreshes a cover that finishes before an active music task, even when the initial cover read preceded submission',async()=>{
 vi.useFakeTimers()
 api.tasks.mockResolvedValue([{id:'task-a',status:'RUNNING'}])
 api.covers.mockResolvedValueOnce({currentCoverId:null,version:0,assets:[],edits:[],aiAvailable:false,automaticPending:false})
  .mockResolvedValue({currentCoverId:'automatic-cover',version:1,assets:[],edits:[],aiAvailable:false,automaticPending:false})
 mount();await flush()
 expect(document.querySelector('#song-result img')).toBeNull()
 await vi.advanceTimersByTimeAsync(5000);await flush()
 expect(document.querySelector('#song-result img')?.getAttribute('src')).toBe('/covers/automatic-cover')
 const calls=api.covers.mock.calls.length
 await vi.advanceTimersByTimeAsync(5000);await flush()
 expect(api.covers).toHaveBeenCalledTimes(calls)
})
it('keeps an existing manual cover without polling for an automatic replacement during music generation',async()=>{
 vi.useFakeTimers()
 api.tasks.mockResolvedValue([{id:'task-a',status:'RUNNING'}])
 api.covers.mockResolvedValue({currentCoverId:'manual-cover',version:1,assets:[],edits:[],aiAvailable:false,automaticPending:false})
 mount();await flush()
 await vi.advanceTimersByTimeAsync(10000);await flush()
 expect(api.covers).toHaveBeenCalledOnce()
 expect(document.querySelector('#song-result img')?.getAttribute('src')).toBe('/covers/manual-cover')
})
it('shows only a player-shaped skeleton until audio is classified, never the creation heading',async()=>{
 const pending=deferred<{asset:AudioAsset;version:number}>();api.selection.mockReturnValue(pending.promise);mount();await flush();expect(visible('.song-loading')).toBe(true);expect(visible('.quick-progress')).toBe(false);expect(visible('.work-detail-top')).toBe(false);expect(visible('.test-lyrics')).toBe(false);pending.resolve({asset:audio,version:1});await flush();expect(visible('#song-result')).toBe(true);expect(visible('.song-loading')).toBe(false);expect(visible('.creation-steps')).toBe(false)
})
it('opens completed music even while progress and service-status reads are unresolved',async()=>{
 const task=deferred<never>(),quick=deferred<never>(),system=deferred<never>();api.tasks.mockReturnValue(task.promise);api.quick.mockReturnValue(quick.promise);api.system.mockReturnValue(system.promise);mount();await flush();expect(visible('#song-result')).toBe(true);expect(visible('.work-detail-top')).toBe(false);expect(visible('.quick-progress')).toBe(false);expect(visible('.test-lyrics')).toBe(false);expect(api.paid).not.toHaveBeenCalled()
})
it('keeps completed music accessible when all auxiliary reads fail',async()=>{
 api.tasks.mockRejectedValue(new Error('tasks offline'));api.quick.mockRejectedValue(new Error('quick offline'));api.system.mockRejectedValue(new Error('system offline'));mount();await flush();expect(visible('#song-result')).toBe(true);expect(document.body.textContent).toContain('已有歌曲仍可试听');expect(visible('.quick-progress')).toBe(false);expect(visible('.description-back-button')).toBe(false)
})
it('loads a selected recording without waiting for the full version list',async()=>{
 const list=deferred<AudioAsset[]>();api.audio.mockReturnValue(list.promise);mount();await flush();expect(visible('#song-result')).toBe(true);expect(visible('.song-loading')).toBe(false);list.reject(new Error('offline'));await flush();expect(visible('#song-result')).toBe(true)
})
it('shows the lyric editor only for a confirmed empty draft',async()=>{
 api.audio.mockResolvedValue([]);api.selection.mockResolvedValue({asset:null,version:0});mount();await flush();expect(visible('#song-result')).toBe(false);expect(visible('.test-lyrics')).toBe(true);expect(visible('.work-detail-top')).toBe(true);expect(visible('.description-back-button')).toBe(true)
})
it('does not mistake failed progress lookup for a draft or enable another submission',async()=>{
 api.audio.mockResolvedValue([]);api.selection.mockResolvedValue({asset:null,version:0});api.quick.mockRejectedValue(new Error('offline'));mount();await flush();expect(visible('.test-lyrics')).toBe(false);expect(document.body.textContent).toContain('原任务不会重复提交');expect(api.paid).not.toHaveBeenCalled()
})
it('shows real generation progress without the lyric editor for an active task',async()=>{
 api.audio.mockResolvedValue([]);api.selection.mockResolvedValue({asset:null,version:0});api.tasks.mockResolvedValue([{id:'task-a',status:'RUNNING'}]);api.quick.mockResolvedValue({id:'quick-a',status:'RUNNING'});mount();await flush();expect(visible('.quick-progress')).toBe(true);expect(visible('.test-lyrics')).toBe(false);expect(api.paid).not.toHaveBeenCalled()
})
it('keeps the current song visible and uses a compact notice for a newer version being made',async()=>{
 api.quick.mockResolvedValue({id:'quick-a',status:'RUNNING'});api.tasks.mockResolvedValue([{id:'task-a',status:'RUNNING'}]);mount();await flush();expect(visible('#song-result')).toBe(true);expect(visible('.work-entry-progress.has-song')).toBe(true);expect(visible('.work-detail-top')).toBe(false);expect(api.paid).not.toHaveBeenCalled()
})
it('reports audio-read failure with a safe retry instead of opening draft controls',async()=>{
 api.audio.mockRejectedValue(new Error('offline'));api.selection.mockRejectedValue(new Error('offline'));mount();await flush();expect(document.body.textContent).toContain('你的作品仍然保留');expect(visible('.test-lyrics')).toBe(false);api.audio.mockResolvedValue([audio]);api.selection.mockResolvedValue({asset:audio,version:1});[...document.querySelectorAll('button')].find(b=>b.textContent==='重新读取歌曲')!.click();await flush();expect(visible('#song-result')).toBe(true);expect(api.paid).not.toHaveBeenCalled()
})
it('ignores a late old-work response after navigating to another song',async()=>{
 const old=deferred<never>();api.work.mockReturnValueOnce(old.promise);mount();await flush();reactive(api.route).params.id='work-b';await flush();expect(visible('#song-result')).toBe(true);old.reject(new Error('old work offline'));await flush();expect(document.body.textContent).not.toContain('old work offline')
})

it.each([false,true])('submits the draft privately even when the saved scope was public (reference selected: %s)',async referenceSelected=>{
 api.route.query={mode:'custom'}
 api.lyricsReady=true
 api.lyricsNeedSave=true
 api.audio.mockResolvedValue([])
 api.selection.mockResolvedValue({asset:null,version:0})
 if(referenceSelected){
  const work=await api.work('work-a')
  api.work.mockResolvedValueOnce({...work,referenceTrackId:'original-track'})
  api.audioReference.mockResolvedValueOnce(true)
 }
 localStorage.setItem('qingfeng.generation-scope:fixture-owner','public')
 mount()
 await flush()
 const reference=document.querySelector<HTMLInputElement>('.generation-reference input')
 if(referenceSelected){
  expect(reference?.checked).toBe(false)
  reference!.click()
 } else expect(reference).toBeNull()
 const generate=document.querySelector<HTMLButtonElement>('.creation-primary')!
 generate.click()
 generate.click()
 await flush()
 expect(api.prepareLyrics).toHaveBeenCalledExactlyOnceWith(true)
 expect(api.paid).toHaveBeenCalledExactlyOnceWith('work-a','lyrics-a',expect.any(String),{scope:'private'},referenceSelected)
 expect(api.publication).not.toHaveBeenCalled()
 expect(document.querySelector('dialog[open]')).toBeNull()
})

it('keeps the published version when submitting a new version privately',async()=>{
 api.authenticated=true
 api.tasks.mockResolvedValue([{id:'original-task',status:'SUCCEEDED',assetId:audio.id,revisionId:confirmed.id}])
 api.revision.mockResolvedValue(confirmed)
 api.restoreRemake.mockImplementation(async work=>work)
 api.publication.mockResolvedValue({...privateState,published:true,song:{assetId:audio.id,title:confirmed.title,coverId:null,onDiscover:true}})
 mount();await flush()
 document.querySelector<HTMLButtonElement>('.regenerate-result')!.click()
 await flush()
 document.querySelector<HTMLButtonElement>('.apply-remake')!.click()
 await flush()
 expect(api.paid).toHaveBeenCalledExactlyOnceWith('work-a','lyrics-a',expect.any(String),{scope:'private'},false)
 expect(api.publish).not.toHaveBeenCalled()
 expect(document.querySelector('#song-result')?.textContent).toContain('已公开 · 广场和歌手主页')
})

it.each(['SAVING', 'FAILED'])('can finalize the archived first recording when the task is %s', async status => {
 const recording = {...audio, generationTaskId:'photo-task', versionNumber:1, finalizationRequired:true}
 api.audio.mockResolvedValue([recording])
 api.selection.mockResolvedValue({asset:recording,version:1})
 api.tasks.mockResolvedValue([{id:'photo-task', status, previewAssetId:recording.id, revisionId:confirmed.id,
   title:confirmed.title, errorCode:status==='FAILED'?'AUDIO_ARCHIVE_FAILED':null}])
 api.revision.mockResolvedValue(confirmed)

 mount(); await flush()
 const button = document.querySelector<HTMLButtonElement>('.finalize-result')!
 expect(button.disabled).toBe(false)
 button.click()
 await flush()
 expect(document.querySelector<HTMLDialogElement>('dialog[aria-labelledby="finalize-song-heading"]')?.open).toBe(true)
})

it('confirms the exact version, then resumes a separate draft from that recording',async()=>{
 const recording={...audio,generationTaskId:'photo-task',versionNumber:2,finalizationRequired:true}
 api.audio.mockResolvedValue([recording])
 api.selection.mockResolvedValue({asset:recording,version:1})
 api.tasks.mockResolvedValue([{id:'photo-task',status:'SUCCEEDED',assetId:recording.id,revisionId:confirmed.id,title:confirmed.title}])
 api.revision.mockResolvedValue(confirmed)
 api.finalize.mockResolvedValue({...recording,finalizedTitle:confirmed.title})
 api.restoreRemake.mockImplementation(async work=>work)
 api.saveRevision.mockResolvedValue({...confirmed,id:'new-lyrics',lyrics:'新版歌词'})
 mount();await flush()
 document.querySelector<HTMLButtonElement>('.finalize-result')!.click()
 await flush()
 const dialog=document.querySelector<HTMLDialogElement>('dialog[aria-labelledby="finalize-song-heading"]')!
 expect(dialog.open).toBe(true)
 expect(dialog.textContent).toContain(`${confirmed.title} · 版本 2`)
 expect(api.finalize).not.toHaveBeenCalled()
 const keepPrivate=[...dialog.querySelectorAll('button')].find(button=>button.textContent?.trim()==='仅定稿，保持私密')!
 keepPrivate.click()
 await flush()
 expect(api.finalize).toHaveBeenCalledExactlyOnceWith('work-a','audio-a',2,1,confirmed.title)
 expect(document.querySelector('.finalize-result')).toBeNull()
 expect(api.publish).not.toHaveBeenCalled()

 document.querySelector<HTMLButtonElement>('.regenerate-result')!.click()
 await flush()
 const draft=document.querySelector<HTMLTextAreaElement>('.test-continuation')!
 expect(draft.value).toBe(confirmed.lyrics)
 draft.value='新版歌词'
 draft.dispatchEvent(new Event('input'))
 document.querySelector<HTMLButtonElement>('.close-remake')!.click()
 await flush()
 document.querySelector<HTMLButtonElement>('.regenerate-result')!.click()
 await flush()
 expect(document.querySelector<HTMLTextAreaElement>('.test-continuation')?.value).toBe('新版歌词')
 document.querySelector<HTMLButtonElement>('.apply-remake')!.click()
 await flush()
 expect(api.saveRevision).toHaveBeenCalledExactlyOnceWith('work-a',1,confirmed.title,'新版歌词',confirmed.id)
 expect(api.paid).toHaveBeenCalledExactlyOnceWith('work-a','new-lyrics',expect.any(String),{scope:'private'},false)
})

it('confirms both versions before scheduling publication while the chosen cover is pending',async()=>{
 const previous={...audio,id:'audio-old',versionNumber:1,finalizedTitle:'原版本'}
 const recording={...audio,generationTaskId:'photo-task',versionNumber:2,finalizationRequired:true}
 const publicState={...privateState,published:true,song:{assetId:previous.id,version:7,title:'原版本',coverId:null,onDiscover:true}}
 const awaiting={requestId:'request',assetId:recording.id,state:'WAITING_COVER'}
 api.authenticated=true
 api.audio.mockResolvedValue([recording,previous])
 api.selection.mockResolvedValue({asset:recording,version:1})
 api.tasks.mockResolvedValue([{id:'photo-task',status:'SUCCEEDED',assetId:recording.id,revisionId:confirmed.id,title:confirmed.title}])
 api.revision.mockResolvedValue(confirmed)
 api.publication.mockResolvedValue(publicState)
 api.reviews.mockResolvedValue([{kind:'SONG_COVER',status:'PENDING'}])
 api.finalizeAndPublish.mockImplementation(async()=>{
  api.intent.mockResolvedValue(awaiting)
  return {asset:{...recording,finalizedTitle:confirmed.title},publication:publicState,intent:awaiting}
 })
 mount();await flush()
 document.querySelector<HTMLButtonElement>('.finalize-result')!.click()
 await flush()
 const dialog=document.querySelector<HTMLDialogElement>('dialog[aria-labelledby="finalize-song-heading"]')!
 expect(dialog.textContent).toContain(`将广场展示从「原版本 · 版本 1」替换为「${confirmed.title} · 版本 2」。`)
 expect(dialog.textContent).toContain('封面正在审核，通过后会自动发布到广场。')
 dialog.querySelector('form')!.dispatchEvent(new Event('submit',{cancelable:true}))
 await flush()
 expect(api.finalizeAndPublish).toHaveBeenCalledExactlyOnceWith('work-a',recording.id,{
  version:2,workVersion:1,title:confirmed.title,requestId:expect.any(String),previousAssetId:previous.id,previousReleaseVersion:7,stageName:undefined,
 })
 expect(api.finalize).not.toHaveBeenCalled()
 expect(document.querySelector('.finalization-notice')?.textContent).toContain('已定稿，等待封面审核')
 expect(document.querySelector('#song-result')?.textContent).toContain('广场展示版本 1')
})

it.each(['试听页','我的音乐'])('requires confirmation to publish the selected version from %s',async entry=>{
 api.authenticated=true
 if(entry==='我的音乐')api.route.query={show:'publication'}
 api.publish.mockResolvedValue({...privateState,published:true,song:{assetId:audio.id,title:confirmed.title,coverId:null,onDiscover:true}})
 mount();await flush()
 expect(document.querySelector('#song-result')?.textContent).toContain('已保存到我的音乐 · 仅自己可见')
 if(entry==='试听页'){
  document.querySelector<HTMLButtonElement>('.publish-result')!.click()
  await flush()
 }
 expect(api.publish).not.toHaveBeenCalled()
 const dialog=document.querySelector<HTMLDialogElement>('.song-publication-dialog')!
 expect(dialog.open).toBe(true)
 expect(dialog.textContent).toContain('晚风把今天吹成一首歌 · 版本 1')
 dialog.querySelector('form')!.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}))
 await flush()
 expect(api.publish).toHaveBeenCalledExactlyOnceWith({workId:'work-a',assetId:audio.id,title:confirmed.title,coverId:null,stageName:undefined})
})

it.each([false,true])('publishes a version card without switching selection, reconfirming a changed release: %s',async changed=>{
 const first={...audio,versionNumber:1}
 const second={...audio,id:'audio-b',versionNumber:2}
 const third={...audio,id:'audio-c',versionNumber:3}
 const release=(asset:AudioAsset,version:number)=>({
  ...privateState,published:true,song:{id:'public-record',version,assetId:asset.id,title:confirmed.title,coverId:null,onDiscover:true},
 })
 api.authenticated=true
 api.audio.mockResolvedValue([third,second,first])
 api.selection.mockResolvedValue({asset:first,version:1})
 api.publication.mockResolvedValue(release(first,20))
 api.publish.mockResolvedValue(release(second,changed?22:21))
 mount();await flush()
 const card=document.getElementById('audio-version-audio-b')!
 const replace=[...card.querySelectorAll('button')].find(button=>button.textContent==='替换广场版本')!
 replace.click();await flush()
 const dialog=document.querySelector<HTMLDialogElement>('.song-publication-dialog')!
 const submit=()=>dialog.querySelector('form')!.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}))
 expect(dialog.textContent).toContain('将广场展示从「版本 1」替换为「版本 2」。')
 expect(api.publish).not.toHaveBeenCalled()
 if(changed){
  api.publication.mockResolvedValue(release(third,21))
  submit();await flush()
  expect(api.publish).not.toHaveBeenCalled()
  expect(dialog.textContent).toContain('将广场展示从「版本 3」替换为「版本 2」。')
 }
 submit();await flush()
 expect(api.publish).toHaveBeenCalledExactlyOnceWith({workId:'work-a',assetId:second.id,title:confirmed.title,coverId:null,stageName:undefined})
 expect(document.querySelector<HTMLInputElement>('input[value="audio-a"]')?.checked).toBe(true)
 expect(api.paid).not.toHaveBeenCalled()
})

it('ignores a stale publication link when the exact song is already public',async()=>{
 api.authenticated=true
 api.route.query={show:'publication'}
 api.publication.mockResolvedValue({...privateState,published:true,song:{
  assetId:audio.id,title:confirmed.title,coverId:null,onDiscover:true,
 }})
 mount();await flush()
 expect(document.querySelector<HTMLDialogElement>('.song-publication-dialog')?.open).not.toBe(true)
 expect(api.publish).not.toHaveBeenCalled()
 expect(document.querySelector('#song-result')?.textContent).toContain('已公开 · 广场和歌手主页')
 expect(api.replace).toHaveBeenCalledWith({query:{},hash:undefined})
})
it.each(['title','cover','withdrawn'])('still confirms intentional publication changes: %s',async change=>{
 api.authenticated=true
 api.route.query={show:'publication'}
 api.publication.mockResolvedValue({...privateState,published:true,song:{
  assetId:audio.id,title:change==='title'?'原来的歌名':confirmed.title,
  coverId:change==='cover'?'previous-cover':null,onDiscover:change!=='withdrawn',
 }})
 mount();await flush()
 expect(document.querySelector<HTMLDialogElement>('.song-publication-dialog')?.open).toBe(true)
 expect(api.publish).not.toHaveBeenCalled()
})

it.each([[false,false],[false,true],[true,false],[true,true]])('allows free renaming regardless of prior publication: onDiscover=%s, legacyLock=%s',async (published,locked)=>{
 api.authenticated=true
 const finalized={...audio,finalizationRequired:true,finalizedTitle:'定稿后的名字',discoverTitleLocked:locked}
 api.audio.mockResolvedValue([finalized]);api.selection.mockResolvedValue({asset:finalized,version:1})
 api.publication.mockResolvedValue(published?{...privateState,published:true,song:{assetId:audio.id,onDiscover:true}}:privateState)
 mount();await flush()
 expect(visible('.rename-result')).toBe(true)
 expect(document.querySelector('#song-result h2')?.textContent).toBe('定稿后的名字')
})

it('reads back an approved public title and updates the page without another write',async()=>{
 publicRecording();mount();await flush()
 const renamed={...audio,finalizationRequired:true,finalizedTitle:'审核后的新歌名',discoverTitleLocked:true}
 api.audio.mockResolvedValue([renamed])
 api.publication.mockResolvedValue({...privateState,published:true,song:{id:'public-record',assetId:audio.id,version:5,title:renamed.finalizedTitle,coverId:null,onDiscover:true}})
 document.querySelector<HTMLButtonElement>('.title-reviewed')!.click();await flush()
 expect(document.querySelector('#song-result h2')?.textContent).toBe('审核后的新歌名')
 expect(api.paid).not.toHaveBeenCalled()
 expect(api.publish).not.toHaveBeenCalled()
})

it('explains when approval succeeded but the latest title could not be read',async()=>{
 publicRecording();mount();await flush()
 api.audio.mockRejectedValueOnce(new Error('temporary read failure'))
 document.querySelector<HTMLButtonElement>('.title-reviewed')!.click();await flush()
 expect(document.querySelector('.publication-feedback')?.textContent).toContain('歌名已通过审核，请刷新页面核对最新名称。')
 expect(api.paid).not.toHaveBeenCalled()
})

function publicRecording() {
 api.authenticated=true
 const finalized={...audio,finalizationRequired:true,finalizedTitle:confirmed.title}
 api.audio.mockResolvedValue([finalized]);api.selection.mockResolvedValue({asset:finalized,version:1})
 api.publication.mockResolvedValue({...privateState,published:true,song:{id:'public-record',assetId:audio.id,version:5,title:confirmed.title,coverId:null,onDiscover:true}})
}

it('makes a public song private without another visibility read and prevents repeated submission',async()=>{
 publicRecording();mount();await flush()
 const response=deferred<typeof privateState>();api.makePrivate.mockReturnValue(response.promise)
 api.publication.mockClear();api.publication.mockRejectedValue(new Error('读取发布状态超时'))
 const button=document.querySelector<HTMLButtonElement>('.publish-result')!
 button.click();button.click();await flush()
 expect(api.makePrivate).toHaveBeenCalledExactlyOnceWith('work-a')
 expect(api.publication).not.toHaveBeenCalled()
 expect(button.disabled).toBe(true)
 expect(document.querySelector('#song-result .publication-feedback')?.textContent).toContain('正在设为私密')
 response.resolve(privateState);await flush()
 expect(document.querySelector('#song-result .publication-feedback')?.textContent).toContain('已从广场和歌手主页撤下')
 expect(button.disabled).toBe(false);expect(button.textContent).toBe('发布到广场')
})

it.each(['WAITING_COVER','PUBLISH_QUEUED'])('allows privacy while finalization status remains %s and the cover read is pending',async state=>{
 vi.useFakeTimers();publicRecording()
 api.covers.mockReturnValue(new Promise(()=>{}))
 api.intent.mockResolvedValueOnce({requestId:'pending-request',assetId:audio.id,state}).mockRejectedValue(new Error('状态查询超时'))
 mount();await flush();await vi.advanceTimersByTimeAsync(5000);await flush()
 const button=document.querySelector<HTMLButtonElement>('.publish-result')!
 expect(button.textContent).toBe('设为私密');expect(button.disabled).toBe(false)
 button.click();await flush()
 expect(api.makePrivate).toHaveBeenCalledExactlyOnceWith('work-a')
 expect(document.querySelector('.finalization-notice')).toBeNull()
 expect(document.querySelector('#song-result .publication-feedback')?.textContent).toContain('已从广场和歌手主页撤下')
})

it('shows privacy failure beside the song actions and lets the user retry',async()=>{
 publicRecording();mount();await flush()
 api.makePrivate.mockRejectedValueOnce(new Error('请求超时，请核对后重试。'))
 document.querySelector<HTMLButtonElement>('.publish-result')!.click();await flush()
 expect(document.querySelector('#song-result .publication-feedback[role="alert"]')?.textContent).toContain('请求超时')
 expect(document.querySelector<HTMLButtonElement>('.publish-result')!.disabled).toBe(false)
 expect(document.querySelector('#song-result')?.textContent).toContain('已公开 · 广场和歌手主页')
 document.querySelector<HTMLButtonElement>('.publish-result')!.click();await flush()
 expect(api.makePrivate).toHaveBeenCalledTimes(2)
 expect(document.querySelector('#song-result .publication-feedback[role="alert"]')).toBeNull()
})

it('ignores an older in-flight finalization response after privacy succeeds',async()=>{
 publicRecording();const status=deferred<unknown>();api.intent.mockReturnValue(status.promise)
 mount();await flush()
 document.querySelector<HTMLButtonElement>('.publish-result')!.click();await flush()
 status.resolve({requestId:'stale-request',assetId:audio.id,state:'PUBLISH_QUEUED'});await flush()
 expect(document.querySelector('.finalization-notice')).toBeNull()
 expect(document.querySelector<HTMLButtonElement>('.publish-result')!.textContent).toBe('发布到广场')
})

it('does not apply a privacy response to another work after navigation',async()=>{
 api.route=reactive(api.route);publicRecording();mount();await flush()
 const response=deferred<typeof privateState>();api.makePrivate.mockReturnValue(response.promise)
 document.querySelector<HTMLButtonElement>('.publish-result')!.click();await flush()
 const other={...audio,id:'other-audio',workId:'work-b',finalizedTitle:'另一首歌'}
 api.audio.mockResolvedValue([other]);api.selection.mockResolvedValue({asset:other,version:1})
 api.route.params.id='work-b';await flush()
 response.resolve(privateState);await flush()
 expect(document.querySelector('#song-result .publication-feedback')).toBeNull()
 expect(api.makePrivate).toHaveBeenCalledExactlyOnceWith('work-a')
})
