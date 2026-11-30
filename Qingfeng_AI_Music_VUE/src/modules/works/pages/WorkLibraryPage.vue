<script setup lang="ts">
import AgentVideoProgress from '../../agent/components/AgentVideoProgress.vue'
import { getArtistProfile, type ArtistRelease } from '../../artist/api/artist'
import { ownerDiscoverCover } from '../../artist/model/discover-shelves'
import PlaybackIcon from '../../../shared/ui/PlaybackIcon.vue'
import SharePanel from '../components/SharePanel.vue'
import { loadWork } from '../../studio'
import { t, formatDate, locale } from '../../../shared/i18n'
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { deleteWork, listWorks, type LibraryItem } from '../api/works'
import { ApiError, ensureCreator, requestJson, apiUrl } from '../../../shared/http/api-client'
import { showLoginDialog } from '../../../shared/identity/login-dialog'
import { coverUrl, loadCovers } from '../api/covers'
import { audioUrl, listAudio, listRevisions, type AudioAsset, type Revision } from '../api/detail'
import { getAudioSelection } from '../api/section-edits'
import { awaitingFinalization } from '../model/song-finalization'
import { librarySongTitle, songBaseTitle } from '../model/song-title'
import { usePlayer } from '../../../shared/player/store'
interface SharedDownload { id:string; title:string; workId:string; assetId:string }
const purchased=ref<SharedDownload[]>([]), purchasedError=ref(''), purchasedLoading=ref(false)
async function loadPurchased(){const epoch=identityEpoch;purchasedLoading.value=true;purchasedError.value='';try{await ensureCreator();const rows=await requestJson<SharedDownload[]>('app/shared-downloads');if(epoch===identityEpoch)purchased.value=rows}catch(e){if(epoch===identityEpoch){purchased.value=[];if(e instanceof ApiError&&e.code==='DOWNLOAD_LOGIN_REQUIRED')showLoginDialog();else purchasedError.value=e instanceof Error?e.message:'读取已购音频失败'}}finally{if(epoch===identityEpoch)purchasedLoading.value=false}}
const tabs = { all: '全部作品', completed: '已完成', draft: '草稿', ready: '待生成' } as const
const works=ref<LibraryItem[]>([]),error=ref(''),loading=ref(false),page=ref(0),filter=ref<keyof typeof tabs>('all'),player=usePlayer()
const discoverReleases = ref(new Map<string, ArtistRelease>())
const deleteTarget=ref<LibraryItem|null>(null),deleteDialog=ref<HTMLDialogElement>(),deleting=ref(false),deleteError=ref(''),completedWarning=ref(false),notice=ref('')
const videoTarget=ref<LibraryItem|null>(null),videoDialog=ref<HTMLDialogElement>()
async function openVideo(item:LibraryItem){player.stopSegment(true);videoTarget.value=item;await nextTick();videoDialog.value?.showModal()}
function closeVideo(){videoDialog.value?.close();videoTarget.value=null}
const shareItem = ref<LibraryItem>()
const shareData = ref<{ asset: AudioAsset; revision: Revision | null; coverId?: string | null; workTitle?: string }>()
const shareError = ref('')
let shareRequest = 0
let shareOpener: HTMLElement | undefined

function openShare(item: LibraryItem, event: MouseEvent) {
  shareOpener = event.currentTarget instanceof HTMLElement ? event.currentTarget : undefined
  shareItem.value = item
  void loadShare()
}

function closeShare(restoreFocus = true) {
  if (!shareItem.value) return
  const request = ++shareRequest
  const opener = shareOpener
  shareItem.value = undefined
  shareData.value = undefined
  shareError.value = ''
  shareOpener = undefined
  if (restoreFocus) void nextTick(() => {
    if (request === shareRequest && opener?.isConnected) opener.focus({ preventScroll: true })
  })
}

async function loadShare() {
  const item = shareItem.value
  if (!item?.audioId) return
  const request = ++shareRequest
  const current = () => alive && request === shareRequest
  const workId = item.work.id
  shareData.value = undefined
  shareError.value = ''
  try {
    const cover = loadCovers(workId).then(state => state.currentCoverId, () => item.coverId)
    const selection = await getAudioSelection(workId).catch(() => undefined)
    if (!current()) return
    // Use the recording shown on the card even if the work's selection changed in another tab.
    const asset = selection?.asset?.id === item.audioId
      ? selection.asset
      : (await listAudio(workId)).find(audio => audio.id === item.audioId)
    if (!current()) return
    if (!asset) throw new Error('音频暂时无法读取，你的作品仍然保留。')
    if (awaitingFinalization(asset)) throw new Error('请先确认这个歌曲版本定稿。')

    const workTitle = asset.origin === 'GENERATED' && item.work.title === songBaseTitle(item.work.title, item.songTitle)
      ? item.work.title : undefined
    let revision: Revision | null = null
    let revisionError = ''
    if (asset.origin === 'IMPORTED') {
      try {
        const [work, history] = await Promise.all([loadWork(workId), listRevisions(workId)])
        const latest = history[0]
        if (latest?.confirmed && latest.workVersion === work.version) revision = latest
        else revisionError = '请先确认歌词版本'
      } catch {
        revisionError = '歌曲对应的歌词暂时无法读取，请刷新后再分享。'
      }
    }
    const coverId = await cover
    if (!current()) return
    shareData.value = { asset, revision, coverId, workTitle }
    shareError.value = revisionError
  } catch (cause) {
    if (current()) shareError.value = cause instanceof Error ? cause.message : '分享状态暂时无法读取'
  }
}

const removed=new Set<string>();let identityEpoch=0
const labels: Record<LibraryItem['status'], string> = {
  LYRICS_DRAFT: '草稿', READY_TO_GENERATE: '待生成', GENERATING: '生成中',
  CHECKING: '结果待核对', COMPLETED: '已完成', GENERATION_FAILED: '生成失败',
}
const shown = computed(() => {
  const selected = filter.value
  if (selected === 'all') return works.value
  return works.value.filter(item => {
    if (selected === 'draft') return item.status === 'LYRICS_DRAFT' || item.awaitingFinalization
    if (selected === 'ready') return !item.audioId && (item.status === 'READY_TO_GENERATE' || item.status === 'GENERATION_FAILED')
    return item.status === 'COMPLETED' && !item.awaitingFinalization
  })
})
function workAction(item: LibraryItem) {
  if (item.awaitingFinalization) return '试听与定稿'
  if (item.audioId) return '试听与分享'
  if (item.status === 'LYRICS_DRAFT') return '完善歌词'
  if (item.status === 'GENERATING' || item.status === 'CHECKING') return '查看生成进度'
  return '继续制作'
}
let alive=true,sequence=0
async function withFinalizationStatus(items: LibraryItem[]) {
  // Older local backends expose finalization on the selected recording but lack the library field.
  return Promise.all(items.map(async item => {
    if (!item.audioId || item.audioOrigin !== 'GENERATED' || item.awaitingFinalization !== undefined) return item
    const selection = await getAudioSelection(item.work.id).catch(() => undefined)
    if (selection?.asset?.id !== item.audioId) return item
    return { ...item, awaitingFinalization: awaitingFinalization(selection.asset) }
  }))
}
async function load(target = page.value, quiet = false) {
  const turn = ++sequence
  if (!quiet) loading.value = true
  error.value = ''
  try {
    const items = await listWorks(target)
    if (!alive || turn !== sequence) return
    const found = await withFinalizationStatus(items)
    if (!alive || turn !== sequence) return
    works.value = found.filter(item => !removed.has(item.work.id))
    page.value = target
    if (works.value.some(item => item.audioId)) void refreshDiscoverCovers(turn)
  } catch (cause) {
    if (alive && turn === sequence) error.value = cause instanceof Error ? cause.message : '读取作品失败'
  } finally {
    if (turn === sequence) loading.value = false
  }
}

async function refreshDiscoverCovers(turn: number) {
  const profile = await getArtistProfile().catch(() => undefined)
  if (!alive || turn !== sequence) return
  const previous = discoverReleases.value
  const published = profile?.published ? profile.songs.filter(song => song.onDiscover) : []
  discoverReleases.value = new Map(published.map(song => [song.workId, song]))
  for (const item of works.value) {
    const { audioId, work } = item
    if (audioId && (previous.get(work.id)?.assetId === audioId || discoverReleases.value.get(work.id)?.assetId === audioId)) {
      player.updateCover(audioId, libraryCover(item))
    }
  }
}
async function askDelete(item:LibraryItem){deleteTarget.value=item;completedWarning.value=!!item.audioId||item.status==='COMPLETED';deleteError.value='';await nextTick();deleteDialog.value?.showModal()}
function closeDelete(){if(deleting.value)return;deleteDialog.value?.close();deleteTarget.value=null;deleteError.value=''}
async function confirmDelete(){
 const item=deleteTarget.value;if(!item||deleting.value)return
 const epoch=identityEpoch;deleting.value=true;deleteError.value=''
 try{await deleteWork(item.work.id,completedWarning.value);if(!alive||epoch!==identityEpoch)return
  if(videoTarget.value?.work.id===item.work.id)closeVideo();if(shareItem.value?.work.id===item.work.id)closeShare(false);removed.add(item.work.id);sequence++;loading.value=false;works.value=works.value.filter(w=>w.work.id!==item.work.id)
  if(player.current?.audio.includes(`/works/${item.work.id}/`))player.reset()
  player.setQueue(works.value.filter(w=>w.audioId).map(track));notice.value='作品已删除';deleteDialog.value?.close();deleteTarget.value=null
  await load(works.value.length===0&&page.value>0?page.value-1:page.value,true)
 }catch(e){
  if(!alive||epoch!==identityEpoch)return
  if(e instanceof ApiError&&e.code==='WORK_DELETE_CONFIRMATION_REQUIRED'){completedWarning.value=true;deleteError.value='作品刚刚生成完成，请阅读警告后再次确认删除。'}
  else if(e instanceof ApiError&&e.status===404&&e.code==='WORK_NOT_FOUND'){
   // 不把任意 404 当成删除成功；按当前身份重读列表后再处理过期卡片。
   try{
    const latest=await withFinalizationStatus(await listWorks(page.value));if(!alive||epoch!==identityEpoch)return
    sequence++;loading.value=false;works.value=latest.filter(row=>!removed.has(row.work.id))
    if(latest.some(row=>row.work.id===item.work.id)){deleteError.value=e.message;return}
    removed.add(item.work.id)
    if(shareItem.value?.work.id===item.work.id)closeShare(false)
    if(player.current?.audio.includes(`/works/${item.work.id}/`))player.reset()
    player.setQueue(works.value.filter(row=>row.audioId).map(track));deleteDialog.value?.close();deleteTarget.value=null
    notice.value='作品已不在当前列表中 已刷新作品列表'
    if(!works.value.length&&page.value>0)await load(page.value-1,true)
   }catch{deleteError.value='暂时无法确认删除结果 请刷新作品列表后重试'}
  }else deleteError.value=e instanceof Error?e.message:'删除失败，请稍后重试。'
 }finally{if(epoch===identityEpoch)deleting.value=false}
}
function libraryCover(item: LibraryItem) {
  const release = discoverReleases.value.get(item.work.id)
  if (release && release.assetId === item.audioId) return ownerDiscoverCover(release)
  if (item.coverId) return coverUrl(item.work.id, item.coverId)
  return locale.value === 'en' ? '/media/library-cover-en.svg' : '/media/library-cover.svg'
}
function track(r:LibraryItem){return {id:r.audioId!,title:librarySongTitle(r),cover:libraryCover(r),audio:audioUrl(r.work.id,r.audioId!),provenance:r.audioOrigin!}}
function play(item:LibraryItem){if(!item.audioId)return;player.setQueue(works.value.filter(w=>w.audioId).map(track));void player.toggle(track(item))}
const timer=window.setInterval(()=>{if(document.visibilityState==='visible'&&!loading.value&&works.value.some(w=>(['GENERATING','CHECKING'].includes(w.status)||['QUEUED','RUNNING','ASSEMBLING','UNCERTAIN'].includes(w.videoState||''))))void load(page.value,true)},8000)
const visible=()=>{if(document.visibilityState==='visible')void load(page.value,true)}
const identityChanged=()=>{identityEpoch++;closeVideo();closeShare(false);purchased.value=[];purchasedError.value='';purchasedLoading.value=false;removed.clear();deleting.value=false;deleteDialog.value?.close();deleteTarget.value=null;notice.value='';works.value=[];discoverReleases.value.clear();filter.value='all';void load(0)}
onMounted(()=>{window.addEventListener('qingfeng:identity-changed',identityChanged);void load();document.addEventListener('visibilitychange',visible)})
onBeforeUnmount(()=>{window.removeEventListener('qingfeng:identity-changed',identityChanged);alive=false;sequence++;shareRequest++;window.clearInterval(timer);document.removeEventListener('visibilitychange',visible)})
</script>
<template><div class="creation-heading"><div><h1>{{ t('想写的、写好的，都在这里。') }}</h1><p class="backend-state">{{ t('故事、歌词和完成的歌曲，都在这里。') }}</p></div><RouterLink class="button" to="/create">{{ t('继续创作一首歌') }}</RouterLink></div><div class="library-toolbar"><div class="library-filters" role="group" :aria-label="t('筛选作品')"><button v-for="(label, id) in tabs" :key="id" type="button" :aria-pressed="filter===id" :class="{active:filter===id}" @click="filter=id">{{ t(label) }}</button></div><button class="text-button" :disabled="loading" @click="load()">{{ t('刷新作品') }}</button></div><p v-if="notice" class="notice" role="status">{{ t(notice) }}</p><p v-if="loading" class="notice" role="status">{{ t('正在读取作品…') }}</p><p v-if="error" class="notice error" role="alert">{{ t(error) }}</p><div v-if="shown.length" class="works-grid"><article v-for="item in shown" :key="item.work.id" class="module-card work-item library-song"><div class="library-art"><img :src="libraryCover(item)" :alt="t('歌曲封面')"><button v-if="item.audioId" class="library-play" :aria-label="player.current?.id===item.audioId&&player.playing?t('暂停'):t('试听歌曲')" @click="play(item)"><PlaybackIcon :playing="player.current?.id===item.audioId&&player.playing"/></button><span class="work-status" :class="item.status.toLowerCase()">{{ t(item.awaitingFinalization ? '待定稿' : labels[item.status] || '草稿') }}</span></div><div class="library-song-copy"><h2><RouterLink v-if="item.audioId && !item.awaitingFinalization" class="library-song-title" :to="`/works/${item.work.id}`">{{ librarySongTitle(item) }}</RouterLink><template v-else>{{ librarySongTitle(item) }}</template></h2><p class="meta">{{ t('送给 {recipient}',{recipient:item.work.recipient}) }} · {{ t(item.work.occasion) }}</p><p v-if="item.status==='GENERATION_FAILED'" class="summary">{{ t('这次创作未完成，打开作品查看详情。故事和歌词都已保留。') }}</p><p v-else-if="item.status==='CHECKING'" class="summary">{{ t('创作结果仍在核对，请打开作品查看，避免重复提交。') }}</p><p v-else-if="!item.audioId" class="summary">{{ item.work.message||item.work.story||t('这个故事，等你慢慢写。') }}</p><p class="meta">{{ t('更新于') }} {{ formatDate(item.work.updatedAt) }}</p><div class="library-work-actions"><button v-if="item.audioId && !item.awaitingFinalization" class="button secondary" type="button" aria-haspopup="dialog" @click="openShare(item, $event)">{{ t('试听与分享') }}</button><RouterLink v-else class="button secondary" :to="`/works/${item.work.id}`">{{ t(workAction(item)) }}</RouterLink><RouterLink v-if="item.audioId && !item.awaitingFinalization" class="button secondary library-publish" :to="{ path: `/works/${item.work.id}`, query: { show: 'publication' } }">{{ t('发布') }}</RouterLink><button v-else class="button secondary library-publish" type="button" disabled :aria-describedby="`publish-hint-${item.work.id}`">{{ t('发布') }}</button></div><p v-if="!item.audioId || item.awaitingFinalization" :id="`publish-hint-${item.work.id}`" class="publish-hint">{{ t(item.awaitingFinalization ? '请先确认这个歌曲版本定稿。' : '歌曲生成完成后即可发布到广场。') }}</p><button v-if="item.videoId" class="button secondary library-mv" type="button" @click="openVideo(item)">{{ item.videoState==='READY'?'播放 MV':'查看 MV 进度' }}</button><button class="library-delete" type="button" :disabled="deleting" @click="askDelete(item)">{{ t('删除作品') }}</button></div></article></div><div v-else-if="!loading&&!error" class="module-card"><h2>{{ works.length?t('这个分类还没有作品'):t('第一首歌，从你的故事开始。') }}</h2><p>{{ t('点击生成后，作品会出现在这里。') }}</p><RouterLink v-if="!works.length" class="button" to="/create">{{ t('制作一首歌') }}</RouterLink></div><div class="actions"><button v-if="page>0" class="button secondary" :disabled="loading" @click="load(page-1)">{{ t('上一页') }}</button><button v-if="works.length===20" class="button secondary" :disabled="loading" @click="load(page+1)">{{ t('下一页') }}</button></div><details class="module-card" @toggle="($event.target as HTMLDetailsElement).open && loadPurchased()"><summary>{{ t('已解锁的分享音频') }}</summary><p v-if="purchasedLoading">{{ t('正在读取…') }}</p><p v-else-if="purchasedError" role="alert">{{ t(purchasedError) }}</p><p v-else-if="!purchased.length">{{ t('暂无已解锁的分享音频') }}</p><ul v-else><li v-for="item in purchased" :key="item.id">{{ item.title }} <a class="button secondary" :href="apiUrl(`app/shared-downloads/${encodeURIComponent(item.id)}`)">{{ t('免费下载') }}</a></li></ul></details><Teleport to="body">
  <SharePanel v-if="shareItem" :key="shareItem.work.id" :open="true" :work-id="shareItem.work.id"
    :asset="shareData?.asset ?? null" :revision="shareData?.revision ?? null" :cover-id="shareData?.coverId"
    :work-title="shareData?.workTitle" :load-error="shareError" @retry="loadShare" @close="closeShare()" />
  <dialog ref="videoDialog" class="work-delete-dialog mv-dialog" aria-label="播放 MV" @cancel.prevent="closeVideo" @click="($event.target===videoDialog)&&closeVideo()"><template v-if="videoTarget?.videoId"><button class="button secondary" type="button" @click="closeVideo">关闭</button><h2>{{ librarySongTitle(videoTarget) }}</h2><AgentVideoProgress :key="videoTarget.videoId" :project-id="videoTarget.videoId" @state-change="state=>{ if(videoTarget)videoTarget.videoState=state }" /></template></dialog><dialog ref="deleteDialog" class="work-delete-dialog" aria-labelledby="work-delete-title" @cancel.prevent="closeDelete" @click="($event.target===deleteDialog)&&closeDelete()"><div v-if="deleteTarget"><p class="delete-eyebrow">{{ t('删除作品') }}</p><h2 id="work-delete-title">{{ t(completedWarning?'删除已完成的歌曲？':'删除这份作品？') }}</h2><p class="delete-song-title">{{ librarySongTitle(deleteTarget) }}</p><p class="delete-warning" :class="{completed:completedWarning}">{{ t(completedWarning?'这首歌已经制作完成。删除后将无法从“我的音乐”找回，原分享链接也将失效。请先下载需要保留的歌曲。':'删除后将从“我的音乐”移除。已提交的制作任务可能继续完成，不会因删除而自动退款。') }}</p><p v-if="deleteError" class="notice error" role="alert">{{ t(deleteError) }}</p><div class="delete-actions"><button class="button secondary" :disabled="deleting" autofocus @click="closeDelete">{{ t('暂不删除') }}</button><button class="button delete-confirm" :disabled="deleting" @click="confirmDelete">{{ t(deleting?'正在删除…':'确认删除') }}</button></div></div></dialog></Teleport></template>



<style scoped>
.library-work-actions{display:flex;flex-wrap:wrap;align-items:center;gap:10px}
.library-song-title{color:inherit;text-decoration:none}
.library-song-title:hover,.library-song-title:focus-visible{text-decoration:underline}
.library-publish:disabled{opacity:.5;cursor:not-allowed}
.publish-hint{margin:8px 0;color:var(--muted,#827875);font-size:12px}

.work-delete-dialog.mv-dialog{width:min(960px,calc(100vw - 32px))}.library-mv{margin:12px 8px 0 0}
.library-delete{display:block;margin-top:16px;padding:8px 12px;border:1px solid #edc6c2;border-radius:12px;background:transparent;color:#bc4236;font:inherit;cursor:pointer}
.library-delete:hover{background:#fff0ec}.library-delete:disabled{opacity:.5;cursor:wait}
.work-delete-dialog{width:min(520px,calc(100vw - 32px));max-height:90dvh;overflow:auto;box-sizing:border-box;padding:32px;border:1px solid #efd4cd;border-radius:26px;background:#fffaf8;color:#252122;box-shadow:0 24px 90px #37202033}
.work-delete-dialog::backdrop{background:#241c1b66;backdrop-filter:blur(4px)}
.delete-eyebrow{margin-top:0;color:#b55043}.work-delete-dialog h2{font-size:26px;margin:12px 0}
.delete-song-title{font-weight:600;overflow-wrap:anywhere}.delete-warning{line-height:1.8;color:#746461}.delete-warning.completed{padding:16px;background:#fff0e9;border-radius:14px;color:#9b3c2c;border:1px solid #efc5b9}
.delete-actions{display:flex;gap:12px;margin-top:24px;flex-wrap:wrap}.delete-actions button{flex:1;white-space:nowrap;min-height:48px;padding:12px 18px;border:1px solid #e9c9c0;border-radius:999px;background:#fffaf8;color:#66514c;font:inherit;font-weight:600;cursor:pointer}.delete-actions .delete-confirm{background:#c43d30;border-color:#c43d30;color:white}.delete-actions button:disabled{opacity:.55;cursor:wait}
</style>
