<script setup lang="ts">
import { ref, watch, onBeforeUnmount, onMounted } from 'vue'
import NavIcon from '../../../shared/ui/NavIcon.vue'
import PlaybackIcon from '../../../shared/ui/PlaybackIcon.vue'
import { locale } from '../../../shared/i18n'
import { listWorks, type LibraryItem } from '../../works/api/works'
import { usePlayer } from '../../../shared/player/store'
import { coverUrl } from '../../works/api/covers'
import { audioUrl } from '../../works/api/detail'
import { librarySongTitle } from '../../works/model/song-title'
import AgentWorkActionDialog from './AgentWorkActionDialog.vue'
const props=defineProps<{refreshKey:string}>()
const emit=defineEmits<{open:[id:string]}>()
const player=usePlayer()
function track(row:LibraryItem) {
  return {id:row.audioId!,title:librarySongTitle(row),audio:audioUrl(row.work.id,row.audioId!),cover:coverUrl(row.work.id,row.coverId),provenance:row.audioOrigin??undefined}
}
function play(row:LibraryItem) {
  if(!row.audioId)return
  player.setQueue(items.value.filter(item=>item.audioId).map(track))
  void player.toggle(track(row))
}
function active(row:LibraryItem){return !!row.audioId && player.current?.id===row.audioId && (player.playing||player.starting)}
const items=ref<LibraryItem[]>([]),busy=ref(false),error=ref(false)
const actionTarget=ref<{item:LibraryItem;action:'delete'|'cancel'}|null>(null),notice=ref('')
const removed=new Set<string>()
function askAction(item:LibraryItem,action:'delete'|'cancel'){notice.value='';actionTarget.value={item,action}}
function deleted(id:string){
  removed.add(id);sequence++;busy.value=false;items.value=items.value.filter(item=>item.work.id!==id)
  const belongs=(audio:string)=>audio.includes(`/works/${encodeURIComponent(id)}/`)
  const remaining=player.tracks.filter(track=>!belongs(track.audio))
  if(player.current&&belongs(player.current.audio))player.reset()
  player.setQueue(remaining)
  actionTarget.value=null;notice.value=tr('作品已删除','Work deleted')
  void refresh()
}
function cancelled(){actionTarget.value=null;notice.value=tr('排队中的创作已取消，故事和歌词已保留。','Queued creation cancelled. Your story and lyrics are saved.');void refresh()}
function openProgress(id:string){actionTarget.value=null;emit('open',id)}
const tr=(zh:string,en:string)=>locale.value==='en'?en:zh
let sequence=0,disposed=false,timer:ReturnType<typeof setTimeout>|undefined
let page=0, hasNext=false
async function fetchPage(reset:boolean){
  if(!reset && (busy.value || !hasNext))return
  const version=++sequence, requested=reset?0:page+1
  busy.value=true;error.value=false
  try{
    const rows=await listWorks(requested)
    if(disposed||version!==sequence)return
    page=requested;hasNext=rows.length===20
    items.value=(reset?rows:[...new Map([...items.value,...rows].map(row=>[row.work.id,row])).values()]).filter(row=>!removed.has(row.work.id))
  }catch{if(!disposed&&version===sequence)error.value=true}
  finally{if(!disposed&&version===sequence)busy.value=false}
}
function refresh(){return fetchPage(true)}
function scrolled(event:Event){
  const list=event.currentTarget as HTMLElement
  if(list.scrollHeight-list.clientHeight-list.scrollTop<48)void fetchPage(false)
}
function changed(){items.value=[];removed.clear();actionTarget.value=null;notice.value='';sequence++;void refresh()}
watch(()=>props.refreshKey,()=>{clearTimeout(timer);timer=setTimeout(()=>void refresh(),400)},{immediate:true})
onMounted(()=>window.addEventListener('qingfeng:identity-changed',changed))
onBeforeUnmount(()=>{disposed=true;sequence++;clearTimeout(timer);window.removeEventListener('qingfeng:identity-changed',changed)})
</script>
<template>
  <section id="agent-library" tabindex="-1" class="producer-shelf">
    <header><h2><NavIcon name="headphones"/>{{ tr('我的作品','My songs') }}</h2></header>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="busy" role="status">{{ tr('正在加载…','Loading…') }}</p>
    <p v-if="error" role="status">{{ tr('作品加载失败','Could not load songs') }} <button @click="refresh">{{ tr('重试','Retry') }}</button></p>
    <div v-else-if="!busy&&!items.length" class="shelf-empty"><NavIcon name="music"/><p>{{ tr('还没有作品','No songs yet') }}</p><small>{{ tr('完成创作后，你的歌曲会出现在这里。','Your songs will appear here as you create them.') }}</small></div>
    <div class="shelf-list" @scroll="scrolled">
      <div v-for="item in items" :key="item.work.id" class="shelf-row">
      <button type="button" class="shelf-song" :class="{'is-playing':active(item)}"
        :aria-pressed="item.audioId ? active(item) : undefined" @click="item.audioId ? play(item) : emit('open',item.work.id)">
        <img :src="coverUrl(item.work.id,item.coverId)" alt=""/><span><strong>{{ librarySongTitle(item) }}</strong>
        <small>{{ item.audioId ? item.work.updatedAt.slice(0,10) : tr('查看作品','Open work') }}</small></span>
      </button>
      <div class="shelf-work-actions">
        <button v-if="['GENERATING','CHECKING'].includes(item.status)" type="button" :disabled="!!actionTarget" :aria-label="tr('取消创作：','Cancel creation: ')+librarySongTitle(item)" @click="askAction(item,'cancel')">{{ tr('取消创作','Cancel creation') }}</button>
        <button type="button" class="shelf-delete" :disabled="!!actionTarget" :aria-label="tr('删除作品：','Delete work: ')+librarySongTitle(item)" @click="askAction(item,'delete')">{{ tr('删除作品','Delete') }}</button>
      </div>
      <button type="button" class="shelf-play" :aria-label="(item.audioId ? active(item) ? tr('暂停：','Pause: ') : tr('播放：','Play: ') : tr('查看作品：','Open work: '))+librarySongTitle(item)" @click="item.audioId ? play(item) : emit('open',item.work.id)"><PlaybackIcon v-if="item.audioId" :playing="active(item)"/><NavIcon v-else name="arrow"/></button>
      </div>
    </div>
    <AgentWorkActionDialog v-if="actionTarget" :item="actionTarget.item" :action="actionTarget.action" @close="actionTarget=null" @deleted="deleted" @cancelled="cancelled" @open="openProgress"/>
  </section>
</template>

<style scoped>
.shelf-row{display:flex;align-items:center;gap:8px;border-bottom:1px solid #d2cae85c}
.producer-shelf .shelf-row .shelf-song{border-bottom:0;padding-right:2px;gap:8px}
.shelf-work-actions{flex:none;display:flex;flex-direction:column;gap:4px;align-items:flex-end;padding:7px 0}
.shelf-work-actions button{min-height:28px;padding:4px 6px;border:1px solid #cbbbe0;border-radius:7px;background:#faf7ffb3;color:#695482;font:inherit;font-size:11px;cursor:pointer;white-space:nowrap}
.shelf-work-actions .shelf-delete{color:#a4475b;border-color:#dfbdc8}.shelf-work-actions button:hover{background:#fff}.shelf-work-actions button:disabled{opacity:.5;cursor:wait}.shelf-work-actions button:focus-visible{outline:2px solid #9171e4;outline-offset:2px}
.shelf-play{flex:none;display:grid;place-items:center;width:28px;height:28px;padding:0;border:1px solid #fff;border-radius:50%;background:#fafbfa;color:#423958;box-shadow:0 2px 6px #55427d24;cursor:pointer}.shelf-play svg{width:13px;height:13px}.shelf-play:focus-visible{outline:2px solid #9171e4;outline-offset:2px}
</style>
