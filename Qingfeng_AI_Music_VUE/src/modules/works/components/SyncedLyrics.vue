<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { t } from '../../../shared/i18n'
import { usePlayer } from '../../../shared/player/store'
import { ApiError } from '../../../shared/http/api-client'
import { allowMusicAdjustment, memberMusicLocked, promptIfMusicLocked } from '../../../shared/identity/music-membership'
import { lyricPosition, plainLyricLines, playbackLyricStatus } from '../../../shared/player/lyric-timeline'
import { getPlaybackLyrics, rewriteLyricLine, syncPlaybackLyrics, type LyricRewriteAction, type PlaybackLyrics } from '../api/detail'
import { comparableLyric, hintedLine, lyricSlices, type EditHint } from '../model/section-edit'
import { rhymeSectionAt, type LyricRhymeSection } from '../model/lyric-rhyme'
import { isLyricLine } from '../model/lyric-line-edit'
import LyricRhymeEditor from './LyricRhymeEditor.vue'
const props=withDefaults(defineProps<{workId:string;assetId:string;lyrics?:string;showTimes?:boolean;language?:string|null;editable?:boolean;editInNewDraft?:boolean;sectionOpen?:boolean;playerTrackId?:string;autoSyncEnabled?:boolean;followEnabled?:boolean;refreshKey?:number}>(),{autoSyncEnabled:true,followEnabled:true})
const emit=defineEmits<{seek:[time:number];edit:[hint?:EditHint];unsaved:[dirty:boolean]}>()
const player=usePlayer(),data=ref<PlaybackLyrics>(),loading=ref(false),syncing=ref(false),error=ref(''),following=ref(true),viewport=ref<HTMLElement>()
const rows=computed(()=>data.value?.lines||[])
const plain=computed(()=>data.value?.status==='INSTRUMENTAL'?[]:plainLyricLines(data.value?.text||props.lyrics||''))
const isCurrent=computed(()=>player.current?.id===(props.playerTrackId||props.assetId))
const position=computed(()=>lyricPosition(rows.value,isCurrent.value?player.time:0))
const active=computed(()=>isCurrent.value?position.value.active:-1)
const timed=computed(()=>data.value?.status==='READY'&&rows.value.length>0)
const phase=computed(()=>!isCurrent.value?'播放歌曲，歌词会随歌声滚动。':player.time<(rows.value[0]?.start||0)?'前奏':player.time>=(rows.value.at(-1)?.end||Infinity)?'尾奏':active.value<0?'间奏':player.playing?'正在演唱':'已暂停')
const canSync=computed(()=>!memberMusicLocked.value&&data.value?.canSync&&['NOT_REQUESTED','FAILED'].includes(data.value.status))
const lineDraft=ref<{hint:EditHint;index:number;text:string;context:string}>()
watch(() => !!lineDraft.value && lineDraft.value.text !== lineDraft.value.hint.text, dirty => emit('unsaved', dirty))
const validDraft=computed(()=>{
  const text=lineDraft.value?.text.trim()
  return !!text&&!/[\r\n\u2028\u2029]/.test(text)
})
const lineInput=ref<HTMLTextAreaElement>(),rewriteBusy=ref(false),suggestion=ref(''),rewriteError=ref('')
const rhymeOpen=ref(false)
const rhymeContext=computed<{section:LyricRhymeSection;manualOnly:boolean}|undefined>(()=>{
  const draft=lineDraft.value
  if(!draft||!isLyricLine(draft.text.trim()))return
  const source=data.value?.text||props.lyrics||''
  const original=lyricSlices(source)
  const selected=original[hintedLine(original,draft.hint)]
  if(selected&&comparableLyric(selected.text)===comparableLyric(draft.hint.text)){
    const section=rhymeSectionAt(source,selected.start,draft.text)
    if(section)return {section,manualOnly:false}
  }
  // Timing rows can differ from the written lines. Offer nearby rows only as explicit references.
  const first=Math.max(0,draft.index-4)
  const nearby=rows.value.slice(first,draft.index+5)
  const lines=nearby.map((row,i)=>i+first===draft.index?draft.text.trim():row.text.trim())
  const lineIndex=lines.slice(0,draft.index-first).filter(isLyricLine).length
  return {section:{lines:lines.filter(isLyricLine),lineIndex},manualOnly:true}
})
const lyricFrozen=computed(()=>!!lineDraft.value||props.sectionOpen)
const rewriteActions: {action:LyricRewriteAction; label:string}[]=[
  {action:'COLLOQUIAL',label:'更顺口'},
  {action:'RHYME',label:'更押韵'},
  {action:'REWRITE',label:'换种表达'},
]
let rewriteTurn=0
function clearLine(){
  rewriteTurn++;lineDraft.value=undefined;rewriteBusy.value=false;suggestion.value='';rewriteError.value='';rhymeOpen.value=false
}
async function editLine(index:number){
  const line=rows.value[index]
  const assetId=props.assetId
  if(!props.editable||!line||!await allowMusicAdjustment()||props.assetId!==assetId)return
  if(lineDraft.value?.index===index){lineInput.value?.focus();return}
  if(lineDraft.value&&lineDraft.value.text!==lineDraft.value.hint.text&&!window.confirm(t('切换歌词范围会替换当前编辑内容，是否继续？')))return
  clearLine()
  const text=comparableLyric(line.text)
  const occurrence=rows.value.slice(0,index).filter(row=>comparableLyric(row.text)===text).length
  const context=rows.value.slice(Math.max(0,index-2),index+3).filter(row=>row!==line).map(row=>row.text).join('\n').slice(0,360)
  lineDraft.value={index,text:line.text,context,hint:{text:line.text,start:line.start,end:line.end,occurrence}}
  clearTimeout(followTimer)
  await nextTick()
  lineInput.value?.focus()
}
async function suggestLine(action:LyricRewriteAction){
  const draft=lineDraft.value,text=draft?.text.trim()
  if(!draft||!text||text.length>160||rewriteBusy.value||promptIfMusicLocked())return
  suggestion.value='';rewriteError.value=''
  if(action==='RHYME'){rhymeOpen.value=!!rhymeContext.value;return}
  rhymeOpen.value=false
  const turn=++rewriteTurn
  rewriteBusy.value=true
  try{
    const value=await rewriteLyricLine(props.workId,{requestId:crypto.randomUUID(),action,line:text,context:draft.context,language:props.language||(/[\u3400-\u9fff]/.test(text)?'zh-CN':'en')})
    if(turn!==rewriteTurn||lineDraft.value?.text.trim()!==text)return
    const candidate=value.text.trim()
    if(!candidate||candidate.length>160||/[\r\n\u2028\u2029]/.test(candidate))throw new Error('未得到可用的单句改写，原歌词已保留。')
    suggestion.value=candidate
  }catch(e){
    if(turn===rewriteTurn)rewriteError.value=e instanceof Error?e.message:'改写暂不可用，原歌词已保留。'
  }finally{if(turn===rewriteTurn)rewriteBusy.value=false}
}
function applyRhyme(replacement:string){
  if(!lineDraft.value||!rhymeOpen.value||props.sectionOpen)return
  lineDraft.value.text=replacement
  rhymeOpen.value=false
  void nextTick(()=>lineInput.value?.focus({preventScroll:true}))
}
async function requestEdit(hint?:EditHint){
  const assetId=props.assetId
  if ((props.editable || props.editInNewDraft) && await allowMusicAdjustment() && props.assetId === assetId) emit('edit',hint)
}
function confirmLine(){
  const draft=lineDraft.value
  if(draft&&validDraft.value&&draft.text.trim()!==draft.hint.text.trim()){
    void requestEdit({...draft.hint,replacement:draft.text.trim()})
  }
}
let sequence=0,disposed=false,followTimer:ReturnType<typeof setTimeout>|undefined,pollTimer:ReturnType<typeof setTimeout>|undefined,pendingKey=''
let automaticAttempted=false,pollUntil=0,pollFailures=0
function storageName(){return `qingfeng.lyrics.timing:${props.assetId}`}
function rememberKey(){try{sessionStorage.setItem(storageName(),pendingKey)}catch{/* 本次挂载仍复用同一个请求键。 */}}
function autoSync(){
  // 仅实际播放本曲、首次尚未请求的时间轴才自动同步。失败和未知结果不自动重发。
  if(props.autoSyncEnabled===false||disposed||loading.value||syncing.value||automaticAttempted||!isCurrent.value||!player.playing||data.value?.status!=='NOT_REQUESTED'||!canSync.value)return
  automaticAttempted=true;void sync()
}
async function load(){
  const turn=++sequence,work=props.workId,asset=props.assetId
  clearTimeout(pollTimer);clearTimeout(followTimer);clearLine();data.value=undefined;error.value='';loading.value=true;syncing.value=false;following.value=true;pendingKey='';pollFailures=0;pollUntil=Date.now()+180000
  try{const saved=sessionStorage.getItem(storageName())||'';if(/^[a-f0-9-]{36}$/i.test(saved))pendingKey=saved}catch{/* 浏览器存储被禁用。 */}
  automaticAttempted=!!pendingKey
  try{const result=await getPlaybackLyrics(work,asset);if(turn!==sequence||disposed)return;data.value=result;await center(false)}
  catch(e){if(turn===sequence&&!disposed){pollFailures++;error.value=e instanceof Error?e.message:'同步歌词读取失败，请重试。'}}
  finally{if(turn===sequence&&!disposed){loading.value=false;autoSync();pollIfNeeded()}}
}
function pollIfNeeded(){
  clearTimeout(pollTimer)
  // 查询可重试，提交不可盲重试；网络波动最多连续重查五次，总等待不超过三分钟。
  if(disposed||syncing.value||Date.now()>=pollUntil||pollFailures>=5||!(data.value?.status==='PREPARING'||data.value?.status==='FETCHING'||data.value?.status==='UNKNOWN'||!data.value&&error.value))return
  const turn=sequence,work=props.workId,asset=props.assetId
  pollTimer=setTimeout(async()=>{
    if(disposed||turn!==sequence)return
    if(document.visibilityState==='hidden'){pollIfNeeded();return}
    try{const value=await getPlaybackLyrics(work,asset);if(turn!==sequence||disposed)return;data.value=value;pollFailures=0;error.value='';await center(false);autoSync()}
    catch{if(turn!==sequence||disposed)return;pollFailures++;error.value='同步歌词读取失败，请重试。'}
    pollIfNeeded()
  },Math.min(15000,3000*2**pollFailures))
}
async function sync(){
  if(syncing.value||loading.value||!canSync.value)return
  const turn=sequence,work=props.workId,asset=props.assetId
  if(data.value?.status==='FAILED')pendingKey=''
  pendingKey ||= crypto.randomUUID();rememberKey();automaticAttempted=true;syncing.value=true;error.value='';clearTimeout(pollTimer)
  try{const result=await syncPlaybackLyrics(work,asset,pendingKey);if(turn!==sequence||disposed)return;data.value=result;following.value=true;await center(false)}
  catch(e){
    if(turn!==sequence||disposed)return
    error.value=e instanceof Error?e.message:'同步歌词暂时不可用。'
    if(!(e instanceof ApiError)||[0,408].includes(e.status)){if(data.value)data.value={...data.value,status:'UNKNOWN'}}
  }
  finally{if(turn===sequence&&!disposed){syncing.value=false;pollFailures=0;pollUntil=Date.now()+180000;pollIfNeeded()}}
}
async function center(smooth=true){
  const turn=sequence;await nextTick()
  if(turn!==sequence||disposed||lyricFrozen.value||props.followEnabled===false||!following.value||!timed.value||!isCurrent.value||!viewport.value)return
  const row=viewport.value.querySelector<HTMLElement>(`[data-line="${position.value.anchor}"]`)
  if(!row)return
  // 只滚动歌词容器，不改变整个页面的位置。
  const top=viewport.value.scrollTop+row.getBoundingClientRect().top-viewport.value.getBoundingClientRect().top-viewport.value.clientHeight/2+row.offsetHeight/2
  viewport.value.scrollTo({top:Math.max(0,top),behavior:smooth&&!window.matchMedia('(prefers-reduced-motion: reduce)').matches?'smooth':'instant'})
}
function manualScroll(){if(!timed.value)return;following.value=false;clearTimeout(followTimer);followTimer=setTimeout(()=>resume(),6000)}
function resume(smooth=true){clearTimeout(followTimer);following.value=props.followEnabled!==false;if(following.value)void center(smooth)}
function jump(time:number){resume(false);emit('seek',time)}
function visible(){if(document.visibilityState==='visible'&&isCurrent.value){resume(false);if(data.value?.status==='PREPARING'||data.value?.status==='FETCHING'||data.value?.status==='UNKNOWN'||!data.value){pollUntil=Date.now()+180000;pollFailures=0;pollIfNeeded()}autoSync()}}
watch(()=>props.followEnabled,()=>resume(false))
watch(()=>[props.workId,props.assetId,props.refreshKey],()=>{void load()},{immediate:true})
watch(()=>[player.playing,isCurrent.value,loading.value,data.value?.status],()=>{autoSync();if(isCurrent.value&&player.playing)resume(false)})
watch(()=>[position.value.anchor,isCurrent.value,timed.value],()=>{if(following.value)void center()})
watch(()=>player.seekVersion,()=>{if(isCurrent.value)resume(false)})
watch(()=>props.sectionOpen,(open,wasOpen)=>{if(!open&&wasOpen)clearLine()})
watch(rhymeContext,()=>{rhymeOpen.value=false})
watch(lyricFrozen,value=>{if(!value)resume(false)})
onMounted(()=>document.addEventListener('visibilitychange',visible))
onBeforeUnmount(()=>{disposed=true;sequence++;rewriteTurn++;clearTimeout(followTimer);clearTimeout(pollTimer);document.removeEventListener('visibilitychange',visible)})
</script>
<template><section class="synced-lyrics" :aria-label="t('歌曲歌词')" :aria-busy="loading||syncing"><div class="synced-lyrics-heading"><h3>{{ t('歌词') }}</h3><span v-if="timed" class="lyric-sync-badge">{{ t('歌词已同步') }}</span><span v-else-if="syncing||data?.status==='FETCHING'" class="lyric-sync-badge">{{ t('正在同步歌词…') }}</span><button v-if="(editable || editInNewDraft) && (timed || plain.length)" type="button" class="lyric-edit-entry" @click="requestEdit()">{{ t(editInNewDraft ? '在新版草稿中调整歌词' : '调整歌词') }}</button></div>
  <p v-if="timed" class="lyric-phase">{{ t(phase) }}</p><p v-else-if="plain.length" class="lyric-phase">{{ t('歌词全文') }}</p>
  <div ref="viewport" class="lyric-viewport" tabindex="0" :aria-label="t('滚动查看歌词')" @wheel.passive="manualScroll" @touchstart.passive="manualScroll" @pointerdown="manualScroll" @keydown.page-down="manualScroll" @keydown.page-up="manualScroll" @keydown.down="manualScroll" @keydown.up="manualScroll">
    <ol v-if="timed" class="lyric-lines"><li v-for="(line,index) in rows" :key="index" :data-line="index" :class="{active:active===index,past:isCurrent&&index<position.anchor,editing:lineDraft?.index===index}"><button :aria-current="active===index?'true':undefined" :aria-label="t('从这句开始播放：{line}',{line:line.text})" @click="jump(line.start)"><time v-if="showTimes">{{ Math.floor(line.start/60) }}:{{ String(Math.floor(line.start%60)).padStart(2,'0') }}</time>{{ line.text }}</button><button v-if="editable" type="button" class="lyric-edit-line" :aria-expanded="lineDraft?.index===index" :aria-label="t('改这句：{line}',{line:line.text})" @click="editLine(index)">{{ t('改这句') }}</button></li></ol>
    <div v-else-if="plain.length" class="plain-lyric-lines"><p v-for="(line,index) in plain" :key="index">{{ line }}</p></div><p v-else-if="!error" class="lyric-empty">{{ loading?t('正在载入歌词…'):t(playbackLyricStatus(data?.status, data?.canSync)) }}</p>
  </div>
  <form v-if="lineDraft" class="playback-line-draft" @submit.prevent="confirmLine">
    <label class="field">{{ t('修改这一句') }}<textarea ref="lineInput" v-model="lineDraft.text" rows="2" maxlength="5000" @input="suggestion='';rhymeOpen=false" /></label>
    <div class="playback-line-actions" :aria-label="t('AI 改写')">
      <button v-for="item in rewriteActions" :key="item.action" type="button" class="text-button" :disabled="rewriteBusy||!validDraft||lineDraft.text.trim().length>160||(item.action==='RHYME'&&!rhymeContext)" :aria-expanded="item.action==='RHYME'?rhymeOpen:undefined" @click="suggestLine(item.action)">{{ t(item.label) }}</button>
    </div>
    <p v-if="rewriteBusy" role="status">{{ t('正在改写这句歌词…') }}</p>
    <p v-if="rewriteError" role="alert">{{ t(rewriteError) }}</p>
    <div v-if="suggestion" class="playback-line-suggestion"><p>{{ suggestion }}</p><button type="button" class="text-button" @click="lineDraft.text=suggestion;suggestion=''">{{ t('使用这句') }}</button></div>
    <LyricRhymeEditor v-if="rhymeOpen&&rhymeContext" :work-id="workId" :section="rhymeContext.section" :language="language"
      :manual-only="rhymeContext.manualOnly" :disabled="sectionOpen" @apply="applyRhyme" @close="rhymeOpen=false" />
    <div class="playback-line-actions">
      <button type="button" class="button secondary" @click="clearLine">{{ t('取消') }}</button>
      <button type="submit" class="button" :disabled="!validDraft||lineDraft.text.trim()===lineDraft.hint.text.trim()">{{ t('确认重唱范围') }}</button>
    </div>
  </form>
  <div class="lyric-controls"><button v-if="timed&&!following&&isCurrent" class="lyric-follow" @click="resume()">{{ t('回到正在唱的歌词') }}</button><span v-else-if="timed" class="lyric-help">{{ t('点一句歌词，从这里开始听') }}</span><template v-else><button v-if="canSync&&(error||data?.status==='FAILED'||automaticAttempted&&!syncing)" class="lyric-fetch" :disabled="syncing||loading" @click="sync">{{ t('重试同步歌词') }}</button><button v-else-if="data?.status==='UNKNOWN'||error" class="lyric-fetch" :disabled="syncing||loading" @click="load">{{ t('刷新歌词') }}</button></template></div>
  <p v-if="error" class="lyric-feedback" role="status">{{ t(error) }}</p><p v-else-if="data?.status==='UNKNOWN'" class="lyric-feedback">{{ t('同步结果仍待确认，暂不重复请求。') }}</p><p v-else-if="data?.status==='FAILED' && plain.length" class="lyric-feedback">{{ t('同步服务暂未返回时间轴，仍可查看歌词全文。') }}</p><p v-else-if="data?.status==='EMPTY' && plain.length" class="lyric-feedback">{{ t('这首音频未返回可用的歌词时间轴。') }}</p><p v-else-if="data?.status==='NOT_REQUESTED' && canSync && plain.length" class="lyric-feedback">{{ t('播放歌曲，歌词会随歌声滚动。') }}</p>
</section></template>
