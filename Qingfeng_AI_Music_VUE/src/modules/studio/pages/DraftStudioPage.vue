<script setup lang="ts">
import { confirmCreation } from '../../../shared/creation/confirmation'
import CreationActionBar from '../components/CreationActionBar.vue'
import LyricLanguagePicker from '../components/LyricLanguagePicker.vue'
import { isLyricLanguageDraft, lyricLanguageError, selectedLyricLanguage } from '../../../shared/i18n/lyric-language'
import { lyricFailureMessage, lyricNeedsOriginalCheck, lyricNewRequestConfirmation, lyricOutcomeUnknownMessage } from '../../works/model/lyric-recovery'
import CreationMusicChoices from '../components/CreationMusicChoices.vue'
import InspirationPanel from '../components/InspirationPanel.vue'
import {chooseInspiration,creationMode,chooseCreationStyle,inspirationLimit,type CreationMode} from '../model/creation-mode'
import {legacyPreferences,validMusicPreferences} from '../../works/model/music-preferences'
import {loadMusicCatalog,loadMusicSettings,saveMusicSettings,type MusicCatalog,type MusicPreferences} from '../../works/api/music-settings'
import QuickCreationProgress from '../components/QuickCreationProgress.vue'
import LyricsTemplatePicker from '../../works/components/LyricsTemplatePicker.vue'
import {useQuickSession} from '../model/use-quick-session'
import {followQuickInBackground} from '../model/background-quick'
import {quickInProgress} from '../api/quick-creation'
import CreditCostHint from '../../../shared/credits/CreditCostHint.vue'
import { useCredits } from '../../../shared/credits/useCredits'
import { checkQuickCreationCredits, guardCredits, quickCreationCost } from '../../../shared/credits/credit-gate'
import { normalizeLyricsStructure, lyricsStructureKey, lyricsStructureQuery, type LyricsStructure } from '../../works/model/lyrics-structure'
import { composeStyleDetailed, splitStyle, styleTail as compileStyleTail } from '../../agent/model/style-compiler'
import { agentLanguage, agentStructure } from '../../agent/model/param-compiler'
import '../styles/inspiration-studio.css'
import StudioAtmosphere from '../components/StudioAtmosphere.vue'
import { t, locale } from '../../../shared/i18n'
import { nextTick, onMounted, onBeforeUnmount, reactive, ref, computed, watch } from 'vue'
import { useRoute, useRouter, onBeforeRouteLeave, onBeforeRouteUpdate } from 'vue-router'
import { getSystemInfo, getPhotoLyricsAvailable, usesLocalPhotoCapability } from '../../../shared/http/system'
import { ApiError, ensureCreator, currentCreatorId, lastKnownCreatorId, associatedGuestCreatorId, resetCreatorSession } from '../../../shared/http/api-client'
import { showLoginDialog } from '../../../shared/identity/login-dialog'
import { readRecovery, writeRecovery, recoveryKey,checkpointRecovery } from '../../../shared/drafts/recovery'
import { loadWork, saveWork, rewriteInspiration, type Work, type DraftInput } from '../api/works'
import { getSongPublication } from '../../artist/api/artist'
import { normalizeVocalGender } from '../model/vocals'
import { styleFromInspiration } from '../model/suggestions'
import { inspirationPresets, type InspirationPreset } from '../model/inspiration-presets'
import { continuationRequestKey, existingContinuationRequestKey, retireContinuationRequestKey } from '../model/lyrics-continuation'
import { generateLyrics, getLyricsRequest, getRevision, getUsage, type Allowance } from '../../works/api/detail'
import { clearAgentBrief, readAgentBrief, shouldApplyAgentBrief } from '../../agent/model/brief'
import { loadSongReference, songReferenceId, type SongReference } from '../model/song-reference'
import { songReferenceResponse } from '../../../shared/http/response-contracts'

const storyFlowVersion = 3
interface Recovery { mode?:CreationMode;preferences?:MusicPreferences;structure?:LyricsStructure;lastSubmittedStructure?:LyricsStructure; songReference?:SongReference; flowVersion?:number; draft:DraftInput; language:string; part:number; draftKey:string; workId?:string; version?:number; dirty:boolean; conflict?:boolean }
function validRecovery(value:unknown):value is Recovery {
  const v = value as Recovery
  return !!v && !!v.draft && ['recipient','occasion','story','message','style','title'].every(k => typeof v.draft[k as keyof DraftInput] === 'string') && isLyricLanguageDraft(v.language) && /^[0-9a-f-]{36}$/i.test(v.draftKey)
}
const route=useRoute(), router=useRouter(), initialized=ref(false), ready=ref(false), aiReady=ref(false), existing=ref<Work>(), baseline=ref(''), saving=ref(false), composing=ref(false), error=ref(''), notice=ref(''), conflict=ref(false), localSaved=ref(true), allowance=ref<Allowance>(), creditShort=ref(false)
const language=ref<string>(locale.value)
const mode=ref<CreationMode>(creationMode(route.query.mode)),quickReady=ref(false),customLyricsReady=ref(false)
const photoReady=ref(false), photoWork=ref(false)
const openingPhoto = ref(false)
async function openPhotoStudio() {
  if (openingPhoto.value) return
  const work = route.query.work
  const turn = initSequence
  openingPhoto.value = true
  try {
    const summit = typeof work === 'string' && (await getSongPublication(work)).summitWork
    if (alive && turn === initSequence) await router.push({ path: '/create/photo', query: summit ? { work } : {} })
  } catch (cause) {
    if (alive && turn === initSequence) error.value = cause instanceof Error ? cause.message : t('暂时无法开启创作，请重试。')
  } finally {
    openingPhoto.value = false
  }
}
const quickSession=useQuickSession()
const {flow:quickFlow,workId:quickWorkId,title:quickTitle,locked:quickLocked,dialogOpen:quickDialogOpen,initialStatus:quickInitialStatus,submissionPending:quickSubmissionPending,unknown:quickUnknown,issue:quickIssue,canResume:quickCanResume}=quickSession
function setQuickDialogOpen(open:boolean){if(open)quickSession.show();else quickSession.close()}
async function viewQuickResult(){
 if(!quickWorkId.value||!quickFlow.value||(quickFlow.value.status!=='SUCCEEDED'&&!quickFlow.value.previewAssetId))return
 await router.push({path:`/works/${quickWorkId.value}`,query:{quick:quickFlow.value.id,mode:'quick',language:quickSession.intent.value?.language||language.value}})
}
const musicCatalog=ref<MusicCatalog>(),preferences=ref<MusicPreferences>(),musicBaseline=ref(''),musicIssue=ref(''),musicPersisted=ref(false)
const musicLoading=ref(false),musicFailureDetail=ref('')
let retryMusicLoad:()=>Promise<void>=async()=>{}
const songReference=ref<SongReference>(), referenceIssue=ref(false)
const hasSongReference=computed(()=>!!songReference.value||!!songReferenceId(route.query.reference)&&!route.query.work)
const customTouched=ref(false)
const musicChanged=computed(()=>!!preferences.value&&JSON.stringify(preferences.value)!==musicBaseline.value)
async function changeMode(next:CreationMode){if(composing.value||rewriting.value||quickLocked.value||next==='quick'&&hasSongReference.value)return;mode.value=next;await router.replace({query:{...route.query,mode:next}})}
const defaultStructure = {templateId:'AAB',chorusFirst:false} as const satisfies LyricsStructure
const structure=ref<LyricsStructure>({...defaultStructure})
let legacyStructure:LyricsStructure|undefined
let lastSubmittedStructure:LyricsStructure|undefined
const { credits, refreshCredits } = useCredits(() => existing.value?.id)
const quickCost = computed(() => quickCreationCost(credits.value))
const compiledParams=computed(()=>splitStyle(draft.style).tail)
const omittedParams=ref<string[]>([])
const validationError=ref('')
const inspirationInput=ref<HTMLTextAreaElement>()
const rewriting=ref(false), rewriteError=ref(''), rewriteStatus=ref('')
const rewriteKey=ref('')
const rewriteBackup=ref<{source:string;result:string}>()
const inspirationPlaceholder=computed(()=>t('写下你的故事、情绪、场景或主题……'))
const continuationFailed=ref(false)
const saveSessionOwner=ref<string>()
const checkingSaveSession=ref(false)
const saveSessionMessage='登录已失效，请使用原账号重新登录后重试保存。'
type LyricAttempt = { workId: string; key: string; language: string; structure: LyricsStructure }
const pendingLyrics = ref<LyricAttempt & { unknown: boolean }>()
const resetting=ref(false)
const draft=reactive<DraftInput>({recipient:'',occasion:String(route.query.occasion||''),story:'',message:'',style:styleFromInspiration(route.query.style),title:'',vocalGender:'AUTO'})
const inspirationEditsDisabled=computed(()=>!initialized.value||resetting.value||composing.value||rewriting.value||quickLocked.value)

function chooseStyle(preset:InspirationPreset) {
  if(inspirationEditsDisabled.value)return
  const selected=chooseCreationStyle(draft,preset,t)
  if(!selected){validationError.value='请先缩短创作描述，为风格提示留出空间。';return}
  Object.assign(draft,selected)
  syncStylePreferences()
  rewriteBackup.value=undefined;rewriteError.value='';rewriteStatus.value='';validationError.value=''
}

async function useInspiration(description:string) {
  if(inspirationEditsDisabled.value)return
  const story=chooseInspiration(draft.story,description)
  if(story===null){
    validationError.value='请先缩短创作描述，为灵感留出空间。'
    return
  }
  draft.story=story
  rewriteBackup.value=undefined;rewriteError.value='';rewriteStatus.value='';validationError.value=''
  await nextTick()
  inspirationInput.value?.focus()
  inspirationInput.value?.setSelectionRange(story.length,story.length)
}
function syncStylePreferences(){
  if(!preferences.value)return
  const defaults={...legacyPreferences({...draft,id:'',version:0,createdAt:'',updatedAt:''}),freeText:''}
  if(customTouched.value||musicPersisted.value)preferences.value={...preferences.value,vocalGender:draft.vocalGender,recipeId:null,choices:{...preferences.value.choices,genre:defaults.choices.genre||[]}}
  else{musicBaseline.value=JSON.stringify(defaults);preferences.value=defaults}
}
const snapshot=():DraftInput=>({...draft,recipient:draft.recipient.trim()})
const dirty=computed(()=>initialized.value && JSON.stringify(snapshot())!==baseline.value)
const hasInspiration = computed(() => photoWork.value || Boolean(draft.story.trim() || draft.message.trim()))
let draftKey:string=crypto.randomUUID(), cacheKey='', alive=true, timer:ReturnType<typeof setTimeout>|undefined, inflight:Promise<Work|undefined>|undefined, internalRoute=false
let recoveredVersion:number|undefined,recoveredWorkId:string|undefined
let localPending=false
let initSequence=0,internalContext:string|undefined
const contextOf=(query:Record<string,unknown>)=>query.work?`work:${String(query.work)}`:query.draft?`draft:${String(query.draft)}`:`new:${songReferenceId(query.reference)||''}`
const asDraft=(work:DraftInput):DraftInput=>({recipient:work.recipient,occasion:work.occasion,story:work.story,message:work.message,style:work.style,title:work.title,vocalGender:normalizeVocalGender(work.vocalGender)})
function recoveryValue():Recovery{return {mode:mode.value,preferences:preferences.value,flowVersion:storyFlowVersion,draft:{...draft},language:language.value,structure:{...structure.value},lastSubmittedStructure,songReference:songReference.value,part:0,draftKey,workId:existing.value?.id||recoveredWorkId,version:existing.value?.version??recoveredVersion,dirty:dirty.value,conflict:conflict.value}}
function remember(force=false) {
  clearTimeout(timer)
  if(!initialized.value||!force&&!localPending)return
  localPending=true
  if(!cacheKey){localSaved.value=false;return}
  const value=recoveryValue()
  localSaved.value=writeRecovery(cacheKey,value)
  localPending=!localSaved.value
  const owner=currentCreatorId(),source=associatedGuestCreatorId()
  const belongs=owner&&(cacheKey.startsWith(recoveryKey(owner,'story',''))||source&&cacheKey.startsWith(recoveryKey(source,'story','')))
  if(existing.value&&belongs&&cacheKey!==recoveryKey(owner,'story',existing.value.id))writeRecovery(recoveryKey(owner,'story',existing.value.id),value)
}
function scheduleLocalSave() {
  if(!initialized.value||resetting.value)return
  // The sync watcher only marks changes, so even immediate navigation can flush them.
  localPending=true
  clearTimeout(timer)
  timer=setTimeout(()=>remember(),500)
}
watch([draft,language,mode,preferences,structure],scheduleLocalSave,{deep:true,flush:'sync'})
watch(preferences,()=>{if(initialized.value&&mode.value==='custom')customTouched.value=true},{deep:true,flush:'sync'})
function restoreTemplate(saved?:LyricsStructure,lastSubmitted?:LyricsStructure){
  legacyStructure=saved?normalizeLyricsStructure(saved):undefined
  lastSubmittedStructure=lastSubmitted?normalizeLyricsStructure(lastSubmitted):undefined
  structure.value=legacyStructure??{...defaultStructure}
}
async function removeSongReference() {
  const reference=songReference.value
  if(reference&&JSON.stringify(preferences.value)===JSON.stringify(reference.preferences)){
    draft.style='自动推荐'
    preferences.value={...reference.preferences,choices:{genre:[],instruments:[]},freeText:'',vocalGender:'AUTO'}
  }
  if(reference&&lyricsStructureKey(structure.value)===lyricsStructureKey(reference.structure))structure.value={...defaultStructure}
  songReference.value=undefined
  referenceIssue.value=false
  remember(true)
  await router.replace({path:'/create',query:{...route.query,reference:undefined,mode:'custom'}})
}
async function initialize() {
  remember()
  const turn=++initSequence,query={...route.query}
  pendingLyrics.value=undefined
  quickSession.reset()
  // Agent 创作整理好的灵感只预填新建草稿；成功接手并写入本机副本后才清除，失败时保留供刷新重试。
  const referenceId=query.work?undefined:songReferenceId(query.reference)
  const agentBrief=!referenceId&&shouldApplyAgentBrief(query)?readAgentBrief():undefined
  // Agent 识别到的参数在这里一次性编译：补充描述进风格文本，语言与段落各有自己的去处。
  const briefTail=compileStyleTail(agentBrief?.params)
  const briefComposition=composeStyleDetailed(agentBrief?.style||styleFromInspiration(query.style),briefTail)
  const briefStyle=briefComposition.style
  const briefLanguage=agentLanguage(agentBrief?.params)
  const briefStructure=agentStructure(agentBrief?.params)
  let agentBriefApplied=false, songReferenceApplied=false
  rewriting.value=false;rewriteError.value='';rewriteStatus.value='';rewriteBackup.value=undefined
  resetting.value=true;ready.value=false;clearTimeout(timer)
  // 切换作品前先收尾正在保存的快照；旧响应不可把新建页面跳回旧作品。
  if(inflight)try{await inflight}catch{/* 旧作品的本机副本仍保留。 */}
  if(turn!==initSequence)return
  localPending=false;localSaved.value=true;initialized.value=false; error.value=''; notice.value=''; conflict.value=false; ready.value=false;saving.value=false
  saveSessionOwner.value=undefined;checkingSaveSession.value=false
  musicIssue.value='';musicFailureDetail.value='';musicLoading.value=false;retryMusicLoad=async()=>{}
  mode.value=referenceId?'custom':creationMode(query.mode);musicCatalog.value=undefined;preferences.value=undefined;musicBaseline.value='';musicPersisted.value=false;customTouched.value=false
  songReference.value=undefined;referenceIssue.value=false
  composing.value=false;photoWork.value=false;language.value=locale.value;restoreTemplate();validationError.value='';existing.value=undefined;recoveredVersion=undefined;recoveredWorkId=undefined;cacheKey='';draftKey=crypto.randomUUID()
  Object.assign(draft,{recipient:'',occasion:String(query.occasion||''),story:agentBrief?.story||'',message:'',style:briefStyle,title:'',vocalGender:agentBrief?.params?.vocal??'AUTO'});baseline.value=JSON.stringify(snapshot())
  if(briefLanguage)language.value=briefLanguage
  if(briefStructure)structure.value=briefStructure
  omittedParams.value=briefComposition.dropped
  try {
    await ensureCreator()
    const system=await getSystemInfo();if(turn!==initSequence)return;ready.value=system.capabilities.workPersistence; aiReady.value=system.capabilities.lyricsGeneration;quickReady.value=system.capabilities.quickCreation===true
    customLyricsReady.value=system.capabilities.customLyricsGeneration??system.capabilities.lyricsGeneration
    if(!usesLocalPhotoCapability)photoReady.value=system.capabilities.photoLyrics===true
    if (!ready.value) throw new Error('暂时无法保存故事，请稍后再试。')
    const id=String(query.work||'')
    cacheKey=recoveryKey(currentCreatorId(),'story',id||String(query.draft||draftKey))
    const local=readRecovery(cacheKey,validRecovery)
    const serverId=id||local?.workId
    const found=serverId?await loadWork(serverId):undefined
    if(turn!==initSequence)return
    existing.value=found
    recoveredVersion=existing.value?.version;recoveredWorkId=existing.value?.id
    if (existing.value) {Object.assign(draft,asDraft(existing.value));baseline.value=JSON.stringify(asDraft(existing.value))}
    else {Object.assign(draft,{recipient:'',occasion:String(query.occasion||''),story:agentBrief?.story||'',message:'',style:briefStyle,title:'',vocalGender:agentBrief?.params?.vocal??'AUTO'});baseline.value=JSON.stringify(snapshot());draftKey=crypto.randomUUID();agentBriefApplied=!!agentBrief}
    if (local) {
      if(songReferenceResponse(local.songReference))songReference.value=local.songReference
      mode.value=referenceId||songReference.value?'custom':creationMode(query.mode||local.mode)
      language.value=local.language;restoreTemplate(local.structure,local.lastSubmittedStructure);draftKey=local.draftKey
      if (local.dirty) {
        Object.assign(draft,asDraft(local.draft))
        conflict.value=!!local.conflict || (!!existing.value && local.version!==undefined && local.version!==existing.value.version)
        if (conflict.value) error.value='另一页面已更新故事。本机内容已保留，请先核对再选择保存或载入。'
      }
    }
    if (!draft.style.trim() || (!query.style && !existing.value && !local && !agentBrief)) {
      draft.style = '自动推荐'
    }
    if(!id){const previousKey=cacheKey;cacheKey=recoveryKey(currentCreatorId(),'story',draftKey);const target=`draft:${draftKey}`;internalContext=target;internalRoute=true;try{await router.replace({path:'/create',query:{...query,draft:draftKey}})}finally{internalRoute=false;if(internalContext===target)internalContext=undefined};if(turn!==initSequence)return;if(previousKey!==cacheKey&&local)writeRecovery(cacheKey,local)}
    const revisionId=typeof query.returnRevision==='string'?query.returnRevision:undefined
    const origin=found&&revisionId&&!local?.structure?getRevision(found.id,revisionId).catch(()=>null):null
    const referenceRead=referenceId&&!found&&!songReference.value?loadSongReference(referenceId).catch(()=>null):undefined
    const initialLanguage=language.value,initialStructure=JSON.stringify(structure.value)
    let catalogRead:Promise<MusicCatalog>|undefined
    let settingsRead:Promise<Awaited<ReturnType<typeof loadMusicSettings>>|null>|undefined
    retryMusicLoad=async()=>{
      if(!alive||turn!==initSequence||musicLoading.value||preferences.value)return
      musicLoading.value=true;musicIssue.value='';musicFailureDetail.value=''
      try{
        const [catalogResult,musicResult]=await Promise.allSettled([
          catalogRead??=(loadMusicCatalog().then(catalog=>{
            if(alive&&turn===initSequence)musicCatalog.value=catalog
            return catalog
          }).catch(cause=>{catalogRead=undefined;throw cause})),
          settingsRead??=(found?loadMusicSettings(found.id).catch(cause=>{settingsRead=undefined;throw cause}):Promise.resolve(null)),
        ])
        if(!alive||turn!==initSequence)return
        if(catalogResult.status==='rejected'||musicResult.status==='rejected'){
          const failure=catalogResult.status==='rejected'?catalogResult.reason:musicResult.status==='rejected'?musicResult.reason:undefined
          musicIssue.value=catalogResult.status==='rejected'?'音乐选项未能加载，请重试。':'草稿音乐设置未能加载，请重试。'
          musicFailureDetail.value=failure instanceof Error?failure.message:''
          return
        }
        const catalog=catalogResult.value,music=musicResult.value
        const [sourceRevision,reference]=await Promise.all([origin,referenceRead])
        if(!alive||turn!==initSequence)return
        if(sourceRevision?.templateId&&JSON.stringify(structure.value)===initialStructure)restoreTemplate(normalizeLyricsStructure(sourceRevision))
        const sourceLanguage=selectedLyricLanguage(sourceRevision?.language)
        if(!local&&sourceLanguage&&language.value===initialLanguage)language.value=sourceLanguage
        musicCatalog.value=catalog
        photoWork.value=!!music?.photoInspiration
        if(reference&&validMusicPreferences(reference.preferences,catalog)){
          songReference.value=reference
          songReferenceApplied=true
          language.value=reference.language
          restoreTemplate(reference.structure)
          draft.style=catalog.groups.find(group=>group.id==='genre')?.options.find(option=>option.id===reference.preferences.choices.genre?.[0])?.zh||'自动推荐'
        }else if(reference!==undefined)referenceIssue.value=true
        const initial=music?.direction?.preferences||(!found?songReference.value?.preferences:undefined)||{...legacyPreferences({...draft,id:'',version:0,createdAt:'',updatedAt:''}),...(agentBrief?{}:{freeText:''}),...(draft.style==='自动推荐'?{choices:{genre:[],instruments:[]}}:{})}
        musicPersisted.value=!!music?.direction;musicBaseline.value=JSON.stringify(initial);preferences.value=initial
        if(!songReferenceApplied&&local?.preferences&&validMusicPreferences(local.preferences,catalog)&&local.version===existing.value?.version){preferences.value=local.preferences;customTouched.value=JSON.stringify(local.preferences)!==musicBaseline.value}
        musicIssue.value=''
      }catch(cause){
        if(alive&&turn===initSequence){musicIssue.value='音乐设置未能恢复，请重试。';musicFailureDetail.value=cause instanceof Error?cause.message:''}
      }finally{if(alive&&turn===initSequence)musicLoading.value=false}
    }
    await retryMusicLoad()
    if(found&&mode.value==='quick')await quickSession.restore(found.id,found.title)
    if(turn!==initSequence)return
    void getUsage().then(v=>{if(turn===initSequence)allowance.value=v.lyrics}).catch(()=>{})
    // 积分余额与歌词价格都从后端读取；读不到时提示整块不显示，不猜测数字。
    void refreshCredits().catch(()=>{})
  } catch(e) {
    if(turn!==initSequence)return
    ready.value=false;error.value=e instanceof Error?e.message:'服务暂时不可用'
    if(e instanceof ApiError && (e.status===0||e.status===408||e.status>=500)){
      const owner=currentCreatorId()||lastKnownCreatorId()
      if(owner){cacheKey=recoveryKey(owner,'story',String(query.work||query.draft||draftKey));const local=readRecovery(cacheKey,validRecovery)
        if(local){Object.assign(draft,asDraft(local.draft));language.value=local.language;restoreTemplate(local.structure,local.lastSubmittedStructure);draftKey=local.draftKey;recoveredVersion=local.version;recoveredWorkId=local.workId;baseline.value='';notice.value='服务暂时连接不上，已恢复本机内容；连接后可重试保存。'}
      }
      ready.value=false
    }
  }
  finally {
    if(turn===initSequence){
      // 旧向导的问题参数统一回到单页灵感编辑，不删除旧草稿内容。
      if(route.query.question!==undefined||route.query.part!==undefined){
        internalRoute=true
        try{await router.replace({path:'/create',query:{...route.query,part:undefined,question:undefined}})}finally{internalRoute=false}
      }
      if(turn!==initSequence||!alive)return
      initialized.value=true;resetting.value=false
      if(agentBriefApplied||songReferenceApplied)remember(true)
      if(agentBriefApplied&&localSaved.value)clearAgentBrief()
    }
  }
}
async function identityChanged() {
  if(!initialized.value||saveSessionOwner.value!==undefined)return
  try{await ensureCreator()}catch(e){ready.value=false;error.value=e instanceof Error?e.message:'身份核对失败，请保留当前编辑后重试。';return}
  const owner=currentCreatorId();if(!owner)return
  const next=recoveryKey(owner,'story',String(route.query.work||route.query.draft||draftKey))
  if(cacheKey===next)return
  remember()
  const source=associatedGuestCreatorId()
  if(source&&cacheKey.startsWith(recoveryKey(source,'story',''))) {
    if(!checkpointRecovery(next,recoveryValue())){ready.value=false;error.value='本机草稿备份失败，请保留当前编辑，恢复浏览器存储后重试。';return}
  }
  await initialize()
}
onMounted(()=>window.addEventListener('qingfeng:identity-changed',identityChanged))
onBeforeUnmount(()=>window.removeEventListener('qingfeng:identity-changed',identityChanged))
onMounted(()=>{
  if(!usesLocalPhotoCapability)return
  void getPhotoLyricsAvailable().then(available=>{if(alive)photoReady.value=available}).catch(()=>{})
})
onMounted(initialize)
watch([()=>contextOf(route.query),()=>route.query.mode],([context,routeMode],[previousContext])=>{
  if(context===internalContext)return
  if(context!==previousContext||routeMode==='custom'&&mode.value!=='custom')void initialize()
})
function persist():Promise<Work|undefined> {
  if(saveSessionOwner.value!==undefined)return Promise.reject(new ApiError(saveSessionMessage,401))
  if(quickWorkId.value)return Promise.resolve(existing.value)
  if (inflight) return inflight
  if (!ready.value || !hasInspiration.value || conflict.value) return Promise.resolve(existing.value)
  if (existing.value && !dirty.value) return Promise.resolve(existing.value)
  const submitted=snapshot(),targetWork=existing.value,requestDraftKey=draftKey,turn=initSequence
  const owner=currentCreatorId()||lastKnownCreatorId()
  const referenceTrackId=songReference.value?songReferenceId(route.query.reference):undefined
  saving.value=true
  inflight=(async()=>{
    try {
      const saved=await saveWork(submitted,targetWork,requestDraftKey,referenceTrackId)
      if(!alive||turn!==initSequence)return saved
      existing.value=saved;baseline.value=JSON.stringify(asDraft(saved));error.value=''
      // 新建向导保留同一个draft地址，浏览器后退不会误变成另一份新草稿。
      remember(true)
      return saved
    } catch(e) {
      if(!alive||turn!==initSequence)throw e
      conflict.value=e instanceof ApiError && e.code==='WORK_VERSION_CONFLICT'
      if(e instanceof ApiError&&e.status===401){
        saveSessionOwner.value=owner
        error.value=saveSessionMessage
      }else error.value=conflict.value?'另一页面已更新故事。本机内容已保留，请先核对再选择保存或载入。':e instanceof Error?e.message:'保存失败，请重试'
      remember(true);throw e
    } finally {inflight=undefined;if(alive&&turn===initSequence)saving.value=false}
  })()
  return inflight
}
async function flush() {
  remember()
  const turn=initSequence
  const check=()=>{if(!alive||turn!==initSequence)throw new Error('页面已切换，已停止后续操作。')}
  if(!ready.value||!hasInspiration.value||conflict.value)throw new Error('请先解决保存问题，再继续创作。')
  if(inflight)await inflight
  check()
  while(!existing.value||dirty.value){const saved=await persist();check();if(!saved||conflict.value)throw new Error('请先解决保存问题，再继续创作。')}
  return existing.value
}
async function applyChosenMusic(work:Work,turn:number){
  const chosen=preferences.value
  if(!chosen||(!(mode.value==='custom'&&!musicPersisted.value)&&!musicChanged.value))return work
  const saved=await saveMusicSettings(work.id,work.version,chosen)
  if(!alive||turn!==initSequence)throw new Error('页面已切换，已停止后续操作。')
  existing.value=saved.work;baseline.value=JSON.stringify(asDraft(saved.work));Object.assign(draft,asDraft(saved.work))
  preferences.value=saved.direction?.preferences||chosen;musicBaseline.value=JSON.stringify(preferences.value);musicPersisted.value=true;remember(true)
  return saved.work
}
async function retry(){
  if(checkingSaveSession.value)return
  try {
    const owner=saveSessionOwner.value
    if(owner!==undefined){
      const turn=initSequence
      checkingSaveSession.value=true
      try{
        resetCreatorSession()
        await ensureCreator()
        if(!alive||turn!==initSequence)return
        if(!owner||currentCreatorId()!==owner){error.value=saveSessionMessage;return}
        saveSessionOwner.value=undefined
      }catch{
        if(alive&&turn===initSequence)error.value=saveSessionMessage
        return
      }finally{if(turn===initSequence)checkingSaveSession.value=false}
    }
    if(!ready.value){
      remember()
      if(!localPending)await initialize()
      return
    }
    await flush()
  }catch{/* 错误或旧页面的副本均保留。 */}
}
function signInToSave(){
  remember(true)
  resetCreatorSession()
  showLoginDialog()
}
async function resolveConflict(useLocal:boolean){
  if(!existing.value)return
  const id=existing.value.id,turn=initSequence
  if(!window.confirm(t(useLocal?'将用本机内容更新服务器故事，确定继续吗？':'载入服务器版本将替换本机修改，确定继续吗？')))return
  try{const latest=await loadWork(id);if(!alive||turn!==initSequence)return;existing.value=latest;baseline.value=JSON.stringify(asDraft(latest));if(!useLocal)Object.assign(draft,asDraft(latest));conflict.value=false;error.value='';remember(true);if(useLocal)await flush()}
  catch(e){if(alive&&turn===initSequence)error.value=e instanceof Error?e.message:'保存失败，请重试'}
}
watch(()=>[draft.story,draft.message,language.value],()=>{validationError.value='';continuationFailed.value=false})
watch(language,()=>{rewriteKey.value=''})
function rejectAnswer(message:string){validationError.value=message;inspirationInput.value?.focus({preventScroll:true})}
/**
 * 改写每次都会调用付费模型：每日免费额度内不扣积分，用完后每次扣一次积分。
 * 余额不足时先刷新一次再判断，避免用过期数字拦下刚充值完的用户；后端仍会再次校验。
 */
async function blockedByRewrite(){
  const gate=await guardCredits(()=>credits.value,refreshCredits,view=>view.rewriteFreeRemaining===0?view.rewriteCost:0)
  if(!gate.blocked)return false
  rewriteError.value=t('积分不足，当前余额 {balance} 积分，改写需要 {cost} 积分。',{balance:gate.balance as number,cost:gate.cost})
  return true
}
async function rewriteIdea() {
  if(rewriting.value||composing.value||quickLocked.value||!initialized.value||resetting.value||conflict.value)return
  if(!draft.story.trim()){rejectAnswer('请先写下一点创作灵感，再使用AI改写。');return}
  const requestedLanguage=selectedLyricLanguage(language.value)
  if(!requestedLanguage){validationError.value=lyricLanguageError;return}
  const source=draft.story, turn=initSequence, owner=currentCreatorId()
  rewriting.value=true;rewriteError.value='';rewriteStatus.value=''
  try {
    if(await blockedByRewrite())return
    const key=rewriteKey.value||(rewriteKey.value=crypto.randomUUID())
    const result=await rewriteInspiration(source,requestedLanguage,key)
    rewriteKey.value=''
    if(!alive||turn!==initSequence||owner!==currentCreatorId())return
    if(draft.story!==source||selectedLyricLanguage(language.value)!==requestedLanguage||conflict.value){rewriteStatus.value='内容已修改，本次改写未覆盖当前输入，请重新改写。';return}
    if(!checkpointRecovery(cacheKey,recoveryValue())){rewriteError.value='无法备份原文，本次改写未覆盖内容。';return}
    rewriteBackup.value={source,result:result.text};draft.story=result.text
    rewriteStatus.value='已优化创作描述，你可以继续编辑或恢复原文。'
  } catch(e) {
    // 后端已把这次请求记为失败：用同一个键重试只会得到「上次未完成」，此时换新键重新发起。
    if(e instanceof ApiError&&e.code==='REWRITE_REQUEST_FAILED')rewriteKey.value=''
    if(alive&&turn===initSequence&&owner===currentCreatorId())rewriteError.value=e instanceof Error?e.message:'AI改写失败，请稍后重试；原文仍会保留。'
  } finally {if(alive&&turn===initSequence)rewriting.value=false; void refreshCredits().catch(()=>{})}
}
function restoreRewrite() {
  const backup=rewriteBackup.value
  if(!backup||rewriting.value||quickLocked.value||draft.story!==backup.result)return
  if(!checkpointRecovery(cacheKey,recoveryValue())){rewriteError.value='无法备份原文，本次改写未覆盖内容。';return}
  draft.story=backup.source;rewriteBackup.value=undefined;rewriteError.value='';rewriteStatus.value='已恢复改写前的原文。'
}
/**
 * 积分不足时先刷新一次余额再判断，避免用过期数字拦下刚充值完的用户；
 * 刷新后仍然不足才拦截。后端在调用模型前还会再校验一次余额，前端拦截不是唯一防线。
 */
async function blockedByCredits(){
  const gate=await guardCredits(()=>credits.value,refreshCredits)
  if(!gate.blocked)return false
  creditShort.value=true
  error.value=t('积分不足，当前余额 {balance} 积分，生成需要 {cost} 积分。',{balance:gate.balance as number,cost:gate.cost})
  return true
}
async function blockedQuickCreation() {
  const result = await checkQuickCreationCredits(refreshCredits)
  if (result.status === 'unavailable') { error.value=t('无法获取积分价格，请稍后重试。'); return true }
  if (result.status === 'ok') return false
  creditShort.value=true
  error.value=t('积分不足，当前余额 {balance} 积分，生成需要 {cost} 积分。',{balance:result.balance,cost:result.cost})
  return true
}
async function submitStory() {
  // 手机输入法可能在用户点提交后才触发 compositionend。
  const input = inspirationInput.value
  if (input && input.value !== draft.story) {
    draft.story = input.value
    await nextTick()
  }
  await continueMaking()
}
function lyricRoute(attempt: LyricAttempt, revision: string) {
  return {path:`/works/${attempt.workId}`,query:{revision,language:attempt.language,...lyricsStructureQuery(attempt.structure)}}
}
function showPendingLyrics(attempt: LyricAttempt, unknown: boolean) {
  pendingLyrics.value={...attempt,unknown}
  error.value=unknown?lyricOutcomeUnknownMessage:'歌词仍在编写中，可以稍后刷新编写状态。'
}
async function checkOriginalLyrics(reserved=false) {
  const attempt=pendingLyrics.value
  if(!attempt||composing.value&&!reserved)return
  const turn=initSequence
  composing.value=true
  error.value=''
  try{
    const state=await getLyricsRequest(attempt.workId,attempt.key)
    if(!alive||turn!==initSequence)return
    if(state.status==='SUCCEEDED'&&state.revisionId){
      pendingLyrics.value=undefined
      await router.push(lyricRoute(attempt,state.revisionId))
    }else if(state.status==='PENDING'||state.status==='QUEUED'||state.status==='UNKNOWN'){
      showPendingLyrics(attempt,state.status==='UNKNOWN')
      return state.status==='UNKNOWN'
    }else{
      pendingLyrics.value=undefined
      continuationFailed.value=true
      error.value=state.status==='FAILED'
        ? lyricFailureMessage(state.errorCode)??'本次歌词编写未完成，可以重新编写。'
        : '暂未查到原请求，可以继续提交原请求。'
    }
  }catch(e){
    if(alive&&turn===initSequence)error.value=e instanceof Error?e.message:lyricOutcomeUnknownMessage
  }finally{if(turn===initSequence&&!reserved)composing.value=false}
}
async function continueMaking(startNew=false) {
  if(saveSessionOwner.value!==undefined){error.value=saveSessionMessage;return}
  if(composing.value || rewriting.value || quickLocked.value || !ready.value || referenceIssue.value)return
  if(pendingLyrics.value&&!startNew){await checkOriginalLyrics();return}
  if(mode.value==='custom'&&(!musicCatalog.value||!preferences.value||musicLoading.value||musicIssue.value))return
  if(!hasInspiration.value){rejectAnswer('请先写下一点创作灵感。');return}
  const requestedLanguage=selectedLyricLanguage(language.value)
  if(!requestedLanguage){validationError.value=lyricLanguageError;return}
  const replaceKey=startNew&&pendingLyrics.value?.unknown?pendingLyrics.value.key:undefined
  const chosenStructure=normalizeLyricsStructure(structure.value)
  composing.value=true;error.value='';notice.value='';creditShort.value=false
  continuationFailed.value=false
  const turn=initSequence
  let writing=false
  let attempt:LyricAttempt|undefined
  try {
    if(startNew){
      if(!replaceKey||mode.value==='quick'&&!hasSongReference.value)return
      if(!(await checkOriginalLyrics(true))||pendingLyrics.value?.key!==replaceKey)return
      if(!(await confirmCreation({title:t('确认生成歌词'),message:t(lyricNewRequestConfirmation),confirmLabel:t('继续生成歌词')})))return
      if(!alive||turn!==initSequence)return
    }
    if(mode.value==='quick'&&!hasSongReference.value){
      if(await blockedQuickCreation()||!alive||turn!==initSequence)return
      quickSession.prepare()
    }
    const work=await flush()
    if(!work||!alive||turn!==initSequence)return
    const prepared=await applyChosenMusic(work,turn)
    if(!alive||turn!==initSequence)return
    if(mode.value==='quick'&&!hasSongReference.value){
      if(!quickReady.value)throw new Error('一键创作暂不可用 可以切换自定义创作')
      // 先固定作品地址，刷新能查询原任务；本站任务受理后仍留在输入页等待。
      const target=`work:${prepared.id}`;internalContext=target;internalRoute=true
      try{
        await router.replace({
          path:'/create',
          query:{...route.query,work:prepared.id,draft:undefined,mode:'quick'},
          state:{studioDraftPromotion:{draft:String(route.query.draft||''),work:prepared.id}},
        })
      }finally{internalRoute=false;if(internalContext===target)internalContext=undefined}
      if(!alive||turn!==initSequence)return
      await quickSession.submit(prepared.id,prepared.version,requestedLanguage,prepared.title)
      return
    }
    writing=true
    // Avoid a second paid generation while an earlier draft request is still running.
    const previousStructure=lastSubmittedStructure??legacyStructure??normalizeLyricsStructure()
    const previousKey=lyricsStructureKey(previousStructure)
    const structureKey=lyricsStructureKey(chosenStructure)
    if(previousKey!==structureKey){
      const legacyKey=existingContinuationRequestKey(prepared.id,prepared.version,requestedLanguage,previousKey)
      if(legacyKey){
        attempt={workId:prepared.id,key:legacyKey,language:requestedLanguage,structure:previousStructure}
        const legacy=await getLyricsRequest(prepared.id,legacyKey)
        if(!alive||turn!==initSequence)return
        // Older drafts without a stored selection can still reopen their original lyrics.
        if(!lastSubmittedStructure&&!legacyStructure&&structureKey===lyricsStructureKey(defaultStructure)&&legacy.status==='SUCCEEDED'&&legacy.revisionId){
          await router.push({path:`/works/${work.id}`,query:{revision:legacy.revisionId,language:requestedLanguage,...lyricsStructureQuery(previousStructure)}})
          return
        }
        if(legacy.status==='PENDING'||legacy.status==='QUEUED'||legacy.status==='UNKNOWN'&&replaceKey!==legacyKey){
          showPendingLyrics(attempt,legacy.status==='UNKNOWN');return
        }
      }
    }
    let key=continuationRequestKey(prepared.id,prepared.version,requestedLanguage,structureKey)
    attempt={workId:prepared.id,key,language:requestedLanguage,structure:chosenStructure}
    const previous=await getLyricsRequest(prepared.id,key)
    if(!alive||turn!==initSequence)return
    if(previous.status==='SUCCEEDED'&&previous.revisionId){pendingLyrics.value=undefined;await router.push(lyricRoute(attempt,previous.revisionId));return}
    if(previous.status==='PENDING'||previous.status==='QUEUED'||previous.status==='UNKNOWN'&&replaceKey!==key){
      showPendingLyrics(attempt,previous.status==='UNKNOWN');return
    }
    await refreshCredits()
    if(!alive||turn!==initSequence||await blockedByCredits()||!alive||turn!==initSequence)return
    if(previous.status==='FAILED'||previous.status==='UNKNOWN'){
      retireContinuationRequestKey(prepared.id,prepared.version,requestedLanguage,structureKey)
      key=continuationRequestKey(prepared.id,prepared.version,requestedLanguage,structureKey)
      attempt.key=key
    }
    pendingLyrics.value=undefined
    lastSubmittedStructure=chosenStructure
    remember(true)
    const revision=await generateLyrics(prepared.id,prepared.version,key,requestedLanguage,'',undefined,chosenStructure)
    if(alive&&turn===initSequence)await router.push(lyricRoute(attempt,revision.id))
  } catch(e){
    if(alive&&turn===initSequence){
      quickSession.abortPreparation()
      if(attempt&&lyricNeedsOriginalCheck(e)){
        pendingLyrics.value={...attempt,unknown:false}
        error.value=lyricOutcomeUnknownMessage
      }else{
        continuationFailed.value=writing
        error.value=saveSessionOwner.value!==undefined?saveSessionMessage:
          (e instanceof ApiError?lyricFailureMessage(e.code):undefined)??(e instanceof Error?e.message:'歌词生成失败，请稍后再试')
      }
    }
  }
  finally{if(turn===initSequence){composing.value=false;void refreshCredits().catch(()=>{})}}
}
async function returnToLyrics(){
  if(composing.value||rewriting.value||quickLocked.value)return
  const turn=initSequence,revision=String(route.query.returnRevision||'')
  composing.value=true;error.value=''
  try{
    const work=await flush()
    if(!work||!alive||turn!==initSequence)return
    const prepared=await applyChosenMusic(work,turn)
    if(alive&&turn===initSequence)await router.push({path:`/works/${prepared.id}`,query:{revision,...lyricsStructureQuery(structure.value)}})
  }catch(e){if(alive&&turn===initSequence)error.value=e instanceof Error?e.message:'设置保存失败，请重试'}
  finally{if(turn===initSequence)composing.value=false}
}
const quickUnrecoverable=()=>!!quickSession.intent.value&&!quickFlow.value&&!quickSession.recoverable.value
function permitLeave(){
  remember()
  if(quickUnrecoverable())return window.confirm(t('浏览器无法保留本次请求标识 请先核对生成进度 确定离开吗'))
  return !localPending||window.confirm(t('当前内容尚未保存，确定离开吗？'))
}
function followAfterLeaving(){
  const flow=quickFlow.value, intent=quickSession.intent.value
  if(!quickWorkId.value||flow&&!quickInProgress(flow.status)||!flow&&!intent)return
  followQuickInBackground({owner:intent?.owner||currentCreatorId(),workId:quickWorkId.value,flowId:flow?.id||intent?.flowId,language:intent?.language||language.value,status:flow?.status})
}
onBeforeRouteLeave(to=>{
  if(!permitLeave())return false
  if(to.params.id!==quickWorkId.value)followAfterLeaving()
})
onBeforeRouteUpdate(to=>{
  if(internalRoute)return
  if(composing.value)return false
  if(contextOf(to.query)!==contextOf(route.query)&&!permitLeave())return false
  if(to.query.work!==quickWorkId.value)followAfterLeaving()
})
const unload=(event:BeforeUnloadEvent)=>{
  remember()
  if(localPending||quickUnrecoverable()){event.preventDefault();event.returnValue=''}
}
const saveOnPageHide=()=>remember()
const saveWhenHidden=()=>{if(document.visibilityState==='hidden')remember()}
onMounted(()=>{
  window.addEventListener('beforeunload',unload)
  window.addEventListener('pagehide',saveOnPageHide)
  document.addEventListener('visibilitychange',saveWhenHidden)
})
onBeforeUnmount(()=>{
  remember();alive=false;initSequence++
  window.removeEventListener('beforeunload',unload)
  window.removeEventListener('pagehide',saveOnPageHide)
  document.removeEventListener('visibilitychange',saveWhenHidden)
})
</script>
<template>
  <div class="story-studio inspiration-studio single-inspiration-studio dual-creation-studio"
    :class="{'custom-creation-mode':mode==='custom','studio-quick-locked':quickLocked}">
    <StudioAtmosphere/>
    <div class="story-introduction">
      <h1>{{ t('从这一刻起，你也是歌手。') }}</h1>
      <p class="studio-introduction-copy">{{ t('用几句话表达你的灵感 AI 会为你写成歌曲') }}</p>
    </div>
    <div class="creation-mode-switch" :class="{'has-photo-mode':photoReady}" role="group" :aria-label="t('选择创作方式')">
      <button type="button" :aria-pressed="mode==='quick'" :disabled="composing||rewriting||quickLocked||hasSongReference" @click="changeMode('quick')">{{ t('快速生成') }}</button>
      <button type="button" :aria-pressed="mode==='custom'" :disabled="composing||rewriting||quickLocked" @click="changeMode('custom')">{{ t('自定义创作') }}</button>
      <button v-if="photoReady" type="button" :disabled="openingPhoto||composing||rewriting||quickLocked" @click="openPhotoStudio">{{ t('用照片写一首歌') }}</button>
    </div>
    <div class="creation-sound-divider" aria-hidden="true"><span></span>ııııı<span></span></div>
    <div class="creation-page-layout"><section class="draft-form story-focus">
      <p v-if="notice" class="notice" role="status">{{ t(notice) }}</p>
      <div v-if="error" class="notice error" role="alert"><p>{{ t(error) }} <RouterLink v-if="creditShort" class="text-button" to="/recharge">{{ t('去充值') }}</RouterLink></p><div class="actions">
        <template v-if="conflict&&!quickLocked"><button class="button secondary" type="button" @click="resolveConflict(true)">{{ t('用本机内容继续') }}</button><button class="button secondary" type="button" @click="resolveConflict(false)">{{ t('载入服务器版本') }}</button></template>
        <template v-else-if="pendingLyrics">
          <button class="button secondary" type="button" :disabled="composing" @click="checkOriginalLyrics()">{{ t('核对歌词进度') }}</button>
          <button v-if="pendingLyrics.unknown && (mode==='custom'||hasSongReference)" class="text-button" type="button" :disabled="composing" @click="continueMaking(true)">{{ t('另起一次编写') }}</button>
        </template>
        <template v-else-if="saveSessionOwner!==undefined">
          <button class="button secondary" type="button" :disabled="checkingSaveSession" @click="signInToSave">{{ t('重新登录') }}</button>
          <button class="button secondary" type="button" :disabled="checkingSaveSession||saving" @click="retry">{{ t('重试保存') }}</button>
        </template>
        <button v-else-if="!quickLocked" class="button secondary" type="button" :disabled="saving||composing" @click="continuationFailed?continueMaking():retry()">{{ t(continuationFailed?'重新编写歌词':'重试保存') }}</button>
      </div></div>
      <p v-if="initialized&&!localSaved" class="save-info">{{ t('浏览器暂时无法保存草稿，请先复制你的创作描述再离开。') }}</p>
      <form @submit.prevent="submitStory" :aria-label="t('写下创作灵感')">
        <fieldset class="draft-fields" :disabled="!initialized||composing||resetting||quickLocked">
          <div v-if="songReference||referenceIssue" class="notice studio-song-reference" :role="referenceIssue?'alert':'status'">
            <div v-if="songReference">
              <strong>{{ t('参考歌曲：{title}', {title:songReference.title}) }}</strong>
              <p>{{ t(songReference.structure.templateId==='AUTO'?'已带入音乐风格，歌词结构可自行选择。':'已带入音乐风格和歌词结构，可按需调整。') }}</p>
            </div>
            <div v-else>
              <p>{{ t('参考歌曲暂时无法读取。') }}</p>
              <button class="text-button" type="button" @click="initialize">{{ t('重试加载') }}</button>
            </div>
            <button class="text-button" type="button" :disabled="rewriting" @click="removeSongReference">{{ t('移除参考') }}</button>
          </div>
          <div class="inspiration-input-box" :class="{'is-invalid':validationError}">
            <div class="inspiration-editor-toolbar">
              <div class="inspiration-rewrite-tools">
                <div class="inspiration-rewrite-action">
                  <button type="button" class="inspiration-label inspiration-rewrite" :disabled="rewriting||!ready||!aiReady||conflict" :aria-busy="rewriting" aria-describedby="inspiration-rewrite-purpose" @click="rewriteIdea"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="m12 3 2.5 6.5L21 12l-6.5 2.5L12 21l-2.5-6.5L3 12l6.5-2.5L12 3ZM21 2v5m-2.5-2.5h5"/></svg>{{ t(rewriting?'AI改写中…':'AI改写') }}</button>
                  <span id="inspiration-rewrite-purpose" class="inspiration-rewrite-purpose">{{ t('帮你把想法写得更具体') }}</span>
                  <CreditCostHint v-if="credits&&credits.enabled&&(credits.rewriteCost>0||credits.rewriteFreeRemaining>0)" class="inspiration-rewrite-cost" :cost="credits.rewriteCost" :balance="credits.balance" :free-remaining="credits.rewriteFreeRemaining" :busy="rewriting" variant="rewrite"/>
                </div>
                <button v-if="rewriteBackup&&draft.story===rewriteBackup.result" class="inspiration-restore" type="button" :disabled="rewriting" @click="restoreRewrite">{{ t('恢复原文') }}</button>
              </div>
              <strong v-if="mode==='custom'" class="creation-story-label">{{ t('写下你的故事') }}</strong>
            </div>
            <textarea id="inspiration-input" ref="inspirationInput" v-model="draft.story" :maxlength="inspirationLimit" :aria-label="t('写下创作灵感')" :placeholder="inspirationPlaceholder" :aria-invalid="!!validationError||undefined" :aria-describedby="validationError?'story-validation':undefined"></textarea>
            <p v-if="compiledParams" class="studio-agent-params">
              <span class="studio-agent-params-title">{{ t('已识别参数') }}</span>
              <span class="studio-agent-params-value">{{ compiledParams }}</span>
            </p>
            <p v-if="omittedParams.length" class="studio-agent-omitted">{{ t('已省略') }}：{{ omittedParams.join('、') }}<small>{{ t('作品描述最多 80 字，放不下的参数没有提交。') }}</small></p>
            <div class="inspiration-input-footer">
              <span class="inspiration-counter">{{ draft.story.length }} / {{ inspirationLimit }}</span>
              <LyricLanguagePicker v-model="language" compact />
            </div>
            <p v-if="rewriteError" class="inspiration-rewrite-message error" role="alert">{{ t(rewriteError) }}</p>
            <p v-else-if="rewriteStatus" class="inspiration-rewrite-message" role="status">{{ t(rewriteStatus) }}</p>
          </div>
          <p v-if="validationError" id="story-validation" class="story-validation" role="alert">{{ t(validationError) }}</p>
          <InspirationPanel :disabled="inspirationEditsDisabled" @choose="useInspiration"/>
          <div v-if="mode==='quick'" class="inspiration-examples" role="group" aria-labelledby="quick-style-label" aria-describedby="inspiration-guidance">
            <span id="quick-style-label">{{ t('选一种风格') }}</span>
            <button v-for="example in inspirationPresets" :key="example.label" type="button" :disabled="rewriting" :aria-pressed="draft.style===example.style" @click="chooseStyle(example)">{{ t(example.label) }}</button>
          </div>
          <p v-if="mode==='quick'" id="inspiration-guidance" class="save-info">{{ t('点击曲风标签添加可编辑的风格描述。') }}</p>
          <CreationMusicChoices v-if="mode==='custom'&&musicCatalog&&preferences" v-model="preferences" :catalog="musicCatalog" :disabled="composing||rewriting||resetting"><template #structure><LyricsTemplatePicker v-model="structure" :disabled="composing||rewriting||resetting||!initialized||quickLocked"/></template></CreationMusicChoices>
          <div v-if="mode==='custom'&&(musicIssue||musicLoading)" class="notice" :class="{error:musicIssue}" role="status" aria-live="polite">
            <p>{{ t(musicLoading?'正在读取音乐选项…':musicIssue) }} <span v-if="musicIssue&&musicFailureDetail">{{ t(musicFailureDetail) }}</span></p>
            <button v-if="musicIssue" type="button" class="text-button" :disabled="musicLoading||composing||rewriting||resetting" @click="retryMusicLoad">{{ t('重试加载音乐设置') }}</button>
          </div>
          <details v-if="draft.recipient||draft.occasion||draft.message" class="legacy-inspiration-context"><summary>{{ t('已保留的旧版作品信息') }}</summary><p v-if="draft.recipient">{{ t('收件人：') }}{{ draft.recipient }}</p><p v-if="draft.occasion">{{ draft.occasion }}</p><p v-if="draft.message" class="legacy-message">{{ draft.message }}</p></details>
          <CreationActionBar class="creation-action-bar story-action-bar" :note="mode==='quick' && credits && quickCost!==null ? t('歌词 {lyrics} · 音乐 {music}', {lyrics:credits.lyricsNextCost??0,music:credits.musicCost}) : t(mode==='quick'?'AI 自动完成歌词与谱曲 生成后即可试听':'确认歌词后再生成音乐')">
            <button class="button creation-primary" type="submit" :disabled="!initialized||composing||rewriting||resetting||quickLocked||!ready||conflict||referenceIssue||(mode==='quick'?!quickReady:!customLyricsReady||!musicCatalog||!preferences||musicLoading||!!musicIssue)">
              <span class="studio-desktop-label">{{ composing?t(mode==='quick'?'正在开始创作…':'正在编写歌词…'):t(mode==='quick'?'一键生成音乐':'生成歌词') }}</span>
              <span class="studio-mobile-label">{{ composing?t(mode==='quick'?'开始创作…':'编写中…'):t(mode==='quick'?'一键生成音乐':'生成歌词') }}</span>
              <span v-if="!composing" aria-hidden="true">→</span>
            </button>
            <template #cost>
              <template v-if="mode==='quick'&&credits&&quickCost!==null">
                <span class="save-info studio-desktop-cost">{{ t('一键创作预计消耗 {cost} 积分（歌词 {lyrics}，音乐 {music}）',{cost:quickCost,lyrics:credits.lyricsNextCost??0,music:credits.musicCost}) }}</span>
                <span class="studio-mobile-cost">{{ t('预计消耗') }} <strong>{{ quickCost }}</strong> {{ t('积分') }}</span>
              </template>
              <CreditCostHint v-else-if="mode!=='quick'&&credits&&credits.enabled&&credits.lyricsNextCost!==null" :cost="credits.lyricsNextCost" :paid-cost="credits.lyricsCost" :balance="credits.balance" :busy="composing" :variant="credits.lyricsNextCost===0?'generate':'regenerate'"/>
            </template>
          </CreationActionBar>
          <p class="inspiration-next-note">{{ t(mode==='quick'?'AI 自动完成歌词与谱曲 生成后即可试听':'下一步可编辑歌词 确认后再生成音乐') }}</p>
          <p v-if="mode==='quick'&&!quickReady&&initialized" class="save-info">{{ t('一键创作暂不可用 可以切换自定义创作') }}</p>
          <div v-if="route.query.returnRevision" class="story-secondary-actions"><button type="button" class="text-button return-to-lyrics" @click="returnToLyrics">{{ t('返回歌词编辑') }}</button></div>
        </fieldset>
      </form>
      <section v-if="quickLocked" class="notice quick-input-lock" role="status"><p>{{ t(quickFlow?.status==='SUCCEEDED'?'本次创作已完成 可试听歌曲或继续创作新歌':quickFlow&&['FAILED','CANCELLED'].includes(quickFlow.status)?'本次创作已结束 可继续原任务或切换自定义创作':'本次创作要求已固定 制作期间不能修改或重复提交') }}</p><button v-if="!quickFlow" class="button secondary" type="button" @click="quickSession.show">{{ t('查看生成进度') }}</button><RouterLink v-if="quickFlow&&['SUCCEEDED','FAILED','CANCELLED'].includes(quickFlow.status)" class="button secondary" to="/create?mode=quick">{{ t('继续创作一首歌') }}</RouterLink></section>
      <section v-if="quickUnknown" class="notice" role="alert"><p>{{ t(quickIssue) }}</p><button v-if="quickCanResume" class="button secondary" type="button" @click="quickSession.resume">{{ t('核对并恢复原请求') }}</button></section>
      <p v-else-if="quickIssue&&!quickLocked" class="notice error" role="alert">{{ t(quickIssue) }}</p>
      <QuickCreationProgress :work-id="quickWorkId" :title="quickTitle||draft.title"
        :initial-flow="quickFlow" :dialog-open="quickDialogOpen" :submission-status="quickInitialStatus"
        :submission-pending="quickSubmissionPending" :submission-issue="quickIssue"
        :result-ready="quickFlow?.status==='SUCCEEDED'" :awaiting-submission="quickUnknown" completion-mode="navigate"
        @resolved="quickSession.resolve" @visibility="setQuickDialogOpen" @view="viewQuickResult"/>
      <p v-if="initialized&&mode==='custom'&&!customLyricsReady" class="notice">{{ t('歌词生成暂不可用，请稍后再试或手动填写') }} <RouterLink v-if="existing" :to="`/works/${existing.id}`">{{ t('手动填写歌词') }}</RouterLink></p>
    </section><aside v-if="mode==='custom'" class="creation-inspiration-aside" aria-label="Cheerful Music"><div class="creation-record"><span>♫</span></div><h2>{{ t('让灵感 变成音乐') }}</h2><p>{{ t('无论是情感 故事 还是一个灵感 都能为你谱写动人的旋律') }}</p><div class="creation-waveform" aria-hidden="true">ııııııııııııııııııı</div><small>{{ t('可以在生成音乐前继续微调') }}</small></aside></div>
    <p class="studio-privacy-note">{{ t('灵感和草稿仅自己可见，分享由你主动创建。') }}</p>
  </div>
</template>

<style scoped>
/* Inserting status cards must not make the browser re-anchor the locked editor. */
:global(html:has(.studio-quick-locked)) { overflow-anchor: none; }
.studio-song-reference { display:flex; align-items:center; justify-content:space-between; gap:.75rem; flex-wrap:wrap; }
.studio-song-reference p { margin:.25rem 0 0; }
</style>
