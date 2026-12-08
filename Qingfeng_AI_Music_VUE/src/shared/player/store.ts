import { computed, ref, watch } from 'vue'
import { defineStore } from 'pinia'
import { NativeAudioPool } from './audio-cache'
import type { LyricLine } from '../../modules/works/api/detail'
import { recordDiscoverPlay, type DiscoverSong } from '../../modules/artist/api/artist'
import { guestPreviewSeconds, listeningSignedIn, listeningGuest, listeningIdentityPending, publicListeningAudio, listeningAudioUrl } from './listening-access'
export interface PlayableTrack {
  id: string
  title: string
  titleKey?: string
  cover: string
  audio: string
  provenance?: 'SAMPLE' | 'IMPORTED' | 'GENERATED'
  genre?: string
  lyricLines?: readonly LyricLine[]
  lyrics?: string
  editorialCounts?: { plays: number; likes: number } | null
  editorialUpload?: boolean
  publication?: Pick<DiscoverSong, 'artistId' | 'stageName' | 'song'>
}
export type RepeatMode = 'default' | 'one' | 'list'
export const usePlayer = defineStore('player', () => {
  const current=ref<PlayableTrack|null>(null),playing=ref(false),starting=ref(false),buffering=ref(false),time=ref(0),duration=ref(0),error=ref(''),queue=ref<PlayableTrack[]>([])
  const discoverPlay = ref<PlayableTrack['publication']>()
  const previewPrompt = ref(false), continueFullSong = ref(false)
  const guestPreview = computed(() => listeningGuest.value && !!current.value && publicListeningAudio(current.value.audio))
  const previewLimited = new Set<string>()
  let resumeTime: number | undefined
  let inMemoryResume: { track: PlayableTrack; time: number; at: number } | undefined
  const resumeKey = 'qingfeng:listening-resume'
  function rememberListeningResume() {
    if (!current.value || !publicListeningAudio(current.value.audio)) return false
    inMemoryResume = { track: current.value, time: time.value, at: Date.now() }
    try { sessionStorage.setItem(resumeKey, JSON.stringify(inMemoryResume)) } catch { /* In-memory playback is still available. */ }
    return true
  }
  function limitPreview(prompt = !previewLimited.has(current.value?.audio ?? '')) {
    if (!guestPreview.value || !current.value) return false
    segment.value = null; starting.value = false; audio?.pause(); stopWaiting(); playing.value = false
    previewLimited.add(current.value.audio)
    time.value = Math.min(guestPreviewSeconds, time.value)
    if (prompt) previewPrompt.value = true
    rememberListeningResume()
    return true
  }
  function dismissPreviewPrompt() { previewPrompt.value = false }
  watch([listeningSignedIn, listeningGuest], ([signedIn], [previousSignedIn, wasGuest]) => {
    if (signedIn === previousSignedIn) return
    if (!signedIn) { reset(); inMemoryResume=undefined; try { sessionStorage.removeItem(resumeKey) } catch { /* optional storage */ }; return }
    if (wasGuest && current.value && publicListeningAudio(current.value.audio)) rememberListeningResume()
    let saved = inMemoryResume
    try { saved = JSON.parse(sessionStorage.getItem(resumeKey) || 'null') ?? saved; sessionStorage.removeItem(resumeKey) } catch { /* optional storage */ }
    inMemoryResume=undefined
    previewPrompt.value = false; previewLimited.clear()
    if (saved && Date.now() - saved.at >= 0 && Date.now() - saved.at < 30 * 60_000 && typeof saved.track?.audio === 'string' && publicListeningAudio(saved.track.audio)
        && Number.isFinite(saved.time) && saved.time >= 0) {
      reset(); current.value = saved.track; queue.value = [saved.track]; autoAdvance = false
      resumeTime = Math.min(guestPreviewSeconds, saved.time); time.value = resumeTime; continueFullSong.value = true
    }
  }, { flush: 'sync' })
  const recordedDiscoverPlays = new Set<string>()

  async function recordPublishedPlayback() {
    const publication = current.value?.publication
    if (!publication) return
    const key = `${publication.song.id}:${publication.song.version}`
    if (recordedDiscoverPlays.has(key)) return
    recordedDiscoverPlays.add(key)
    try {
      await recordDiscoverPlay(publication.song)
      discoverPlay.value = publication
    } catch {
      recordedDiscoverPlays.delete(key)
    }
  }
  const queueIndex=computed(()=>queue.value.findIndex(track=>track.id===current.value?.id&&track.audio===current.value?.audio))
  const hasQueue=computed(()=>queue.value.length>1&&queueIndex.value>=0)
  const tracks=computed(()=>Object.freeze(queue.value.map(track=>Object.freeze({...track}))))
  const repeatPreference=ref<RepeatMode>('default')
  const repeatMode=computed(()=>repeatPreference.value==='list'&&!hasQueue.value?'default':repeatPreference.value)
  const repeatOne=computed(()=>repeatMode.value==='one')
  function setRepeatMode(mode:RepeatMode){if(mode!=='list'||hasQueue.value)repeatPreference.value=mode}
  function toggleRepeat(){setRepeatMode(repeatOne.value?'default':'one')}
  const seekVersion=ref(0),segment=ref<{track:string;start:number;end:number;loop:boolean}|null>(null)
  const volume=ref(readVolume()),muted=ref(false)
  function readVolume(){try{const raw=localStorage.getItem('qingfeng.player.volume');const value=raw===null?1:Number(raw);return Number.isFinite(value)?Math.min(1,Math.max(0,value)):1}catch{return 1}}
  function applyVolume(){if(audio){audio.volume=volume.value;audio.muted=muted.value}}
  function setVolume(value:number){if(!Number.isFinite(value))return;volume.value=Math.min(1,Math.max(0,value));muted.value=false;applyVolume();try{localStorage.setItem('qingfeng.player.volume',String(volume.value))}catch{/* Storage may be disabled. */}}
  function toggleMute(){if(volume.value===0){setVolume(0.5);return}muted.value=!muted.value;applyVolume()}
  let audio:HTMLAudioElement|undefined,operation=0,waitingTimer:ReturnType<typeof setTimeout>|undefined,autoAdvance=true
  type SegmentState={track:string;start:number;end:number;loop:boolean}
  type RestoreState={time:number;paused:boolean;playbackRate:number;segment:SegmentState|null;playing:boolean;starting:boolean;buffering:boolean;duration:number;queue:PlayableTrack[];autoAdvance:boolean}
  // 签名过期兜底：以原始同源 URL 计数，池 key 恒为 track.audio；全过程不触碰 pool 的 Map。
  const autoRetries=new Map<string,number>()
  let reauthSequence=0,reauthPending=false,pendingRestore=false,restoreOperation=0
  let restoreTimer:ReturnType<typeof setTimeout>|undefined,seekGuardTimer:ReturnType<typeof setTimeout>|undefined
  let restoreSeekGuard=false,reauthCleanup:(()=>void)|null=null
  const same=(track:PlayableTrack)=>current.value?.id===track.id&&current.value?.audio===track.audio
  function stopWaiting(){clearTimeout(waitingTimer);buffering.value=false}
  function readDuration(){const value=audio&&Number.isFinite(audio.duration)?audio.duration:0;duration.value=guestPreview.value&&value>=29.8&&value<=30?30:value}
  function isSample(){return /^\/media\/(?:sample-[a-z0-9-]+\.mp3|recommendations\/(?:[a-z0-9-]+-[a-f0-9]{12}-preview-128|nyc-summit-[a-z0-9-]+-[a-f0-9]{12}-original)\.mp3)$/.test(current.value?.audio||'')}
  function isPublicCdnAudio(){
    const url = current.value?.audio ?? ''
    return /^(?:https:\/\/cheerfulmusic\.com)?\/api\/public\/(?:artists\/[^/?#]+\/songs\/[^/?#]+\/\d+|editorial\/uploads\/[0-9a-f-]{36})\/audio(?:[?#]|$)/.test(url)
  }
  function waitForAudio(){
    stopWaiting();buffering.value=true
    waitingTimer=setTimeout(()=>{
      if ((isSample() || isPublicCdnAudio()) && reauthorize(false,true)) return
      operation++;starting.value=false;audio?.pause();stopWaiting();error.value='播放等待时间较长，请点击重试。'
    },15000)
  }
  /** 重定向后 currentSrc 可能保留同源地址；推荐音频还通过受限的媒体路径识别。 */
  function cdnSigned(element:HTMLAudioElement){try{return element.currentSrc.includes('auth_key=')||(isSample()&&/[?&]x-oss-signature=/i.test(element.currentSrc))}catch{return false}}
  function retriable(code:number|null,element:HTMLAudioElement|undefined){
    if(code===2)return true
    if(code===4)return !!element&&(cdnSigned(element)||isSample())
    return false
  }
  function cancelReauth(){
    if(reauthCleanup){reauthCleanup();reauthCleanup=null}
    clearTimeout(restoreTimer);restoreTimer=undefined
    clearTimeout(seekGuardTimer);seekGuardTimer=undefined
    restoreSeekGuard=false;reauthPending=false;pendingRestore=false
  }
  function finishReauth(success:boolean){
    cancelReauth()
    if(success)return
    stopWaiting();starting.value=false;playing.value=false
    error.value='音频无法加载，链接可能已失效或文件已损坏。可点击重试。'
  }
  /** 一次性重新授权：重新请求原始同源 URL 拿新的 302，不调用 element.load()、不碰池。 */
  function reauthorize(fromUser=false,stalled=false):boolean{
    const element=audio,track=current.value
    if(!element||!track||reauthPending||pendingRestore)return false
    const code=element.error?.code??null
    if(!fromUser&&!stalled&&!retriable(code,element))return false
    const key=track.audio,used=autoRetries.get(key)??0
    if(fromUser)autoRetries.set(key,0)
    else{if(used>=1)return false;autoRetries.set(key,used+1)}
    const snapshot:RestoreState={
      time:Number.isFinite(element.currentTime)?element.currentTime:time.value,
      paused:element.paused && !(starting.value && (isSample() || isPublicCdnAudio())),
      playbackRate:Number.isFinite(element.playbackRate)?element.playbackRate:1,
      segment:segment.value?{...segment.value}:null,
      playing:playing.value,starting:starting.value,buffering:buffering.value,
      duration:duration.value,queue:[...queue.value],autoAdvance
    }
    restoreOperation=++operation
    reauthPending=true;pendingRestore=true
    error.value='';stopWaiting();playing.value=false;starting.value=!snapshot.paused
    const onReady=()=>{
      if(operation!==restoreOperation||element!==audio||!reauthPending){cancelReauth();return}
      restoreSeekGuard=true
      clearTimeout(seekGuardTimer)
      seekGuardTimer=setTimeout(()=>{restoreSeekGuard=false},1000)
      try{
        element.playbackRate=snapshot.playbackRate
        const d=Number.isFinite(element.duration)&&element.duration>0?element.duration:snapshot.duration
        const part=snapshot.segment
        let target=Math.min(Math.max(0,snapshot.time),d>0?d:Math.max(0,snapshot.time))
        if(part&&snapshot.time>=part.end){
          if(part.loop){target=Math.min(part.start,d>0?d:part.start);segment.value={...part}}
          else{segment.value=null;target=Math.min(part.end,d>0?d:part.end)}
        }else segment.value=part?{...part}:null
        element.currentTime=target;time.value=target
      }catch{/* 恢复失败不阻断播放；由 play() 或恢复超时给出终态 */}
      readDuration()
      seekVersion.value++
      pendingRestore=false;reauthPending=false
      clearTimeout(restoreTimer);restoreTimer=undefined
      if(reauthCleanup){reauthCleanup();reauthCleanup=null}
      starting.value=!snapshot.paused
      if(snapshot.paused){element.pause();stopWaiting();return}
      waitForAudio()
      void element.play().catch((cause:unknown)=>{
        if(operation!==restoreOperation||element!==audio)return
        starting.value=false;stopWaiting();playing.value=false
        error.value=cause instanceof Error&&cause.name==='NotAllowedError'?'浏览器暂停了播放，请点击播放继续。':'音频无法加载，链接可能已失效或文件已损坏。可点击重试。'
      })
    }
    element.addEventListener('loadedmetadata',onReady)
    reauthCleanup=()=>element.removeEventListener('loadedmetadata',onReady)
    clearTimeout(restoreTimer)
    restoreTimer=setTimeout(()=>{if(reauthPending)finishReauth(false)},15000)
    // 只改 element.src 强制重新命中同源地址；路径不变、后端忽略该参数；active() 仍比对闭包里的原始 source。
    const source=listeningAudioUrl(track.audio),separator=source.includes('?')?'&':'?'
    element.src=source+separator+'reauth='+(++reauthSequence)
    return true
  }
  const pool=new NativeAudioPool((source, provided)=>{
    const element=provided ?? new Audio()
    element.preload='auto'
    const active=()=>element===audio&&current.value?.audio===source
    element.addEventListener('timeupdate',()=>{
      if(!active()||pendingRestore)return
      if(element.currentTime>time.value)stopWaiting();time.value=element.currentTime
      if (guestPreview.value && time.value >= guestPreviewSeconds) { limitPreview(); return }
      const part=segment.value
      if(part&&current.value?.id===part.track&&!element.paused&&time.value>=part.end){
        if(part.loop){element.currentTime=part.start;time.value=part.start;seekVersion.value++}else{element.pause();segment.value=null}
      }
    })
    element.addEventListener('seeking',()=>{if(active()&&!pendingRestore){time.value=element.currentTime;if(guestPreview.value&&time.value>=guestPreviewSeconds){element.currentTime=guestPreviewSeconds;limitPreview()}}})
    element.addEventListener('seeked',()=>{
      if(!active())return
      time.value=element.currentTime
      if(pendingRestore||restoreSeekGuard){restoreSeekGuard=false;clearTimeout(seekGuardTimer);return}
      seekVersion.value++;if(element.readyState>=3)stopWaiting()
    })
    element.addEventListener('loadedmetadata',()=>{if(active()){
      readDuration()
      if(resumeTime!==undefined&&listeningSignedIn.value){element.currentTime=Math.min(resumeTime,element.duration||resumeTime);time.value=element.currentTime;resumeTime=undefined}
    }})
    element.addEventListener('durationchange',()=>{if(active())readDuration()})
    element.addEventListener('play',()=>{if(active())playing.value=true})
    element.addEventListener('playing',()=>{
      if (!active() || element.paused) return
      playing.value=true;starting.value=false;stopWaiting()
      void recordPublishedPlayback()
    })
    element.addEventListener('pause',()=>{if(active()){playing.value=false;stopWaiting()}})
    element.addEventListener('waiting',()=>{if(active()&&!pendingRestore&&(starting.value||!element.paused))waitForAudio()})
    element.addEventListener('stalled',()=>{if(active()&&!pendingRestore&&(starting.value||!element.paused)&&!buffering.value)waitForAudio()})
    element.addEventListener('canplay',()=>{if(active())stopWaiting()})
    element.addEventListener('error',()=>{
      if(!active()||!element.error)return
      const code=element.error.code
      if(code===1)return
      if(reauthPending||pendingRestore){finishReauth(false);return}
      if(retriable(code,element)&&reauthorize())return
      error.value='音频无法加载，链接可能已失效或文件已损坏。可点击重试。';playing.value=false;starting.value=false;stopWaiting()
    })
    element.addEventListener('ended',()=>{
      if(!active()||pendingRestore)return
      playing.value=false;starting.value=false;stopWaiting()
      // The server derivative ends just below 30s to account for encoder padding.
      if (guestPreview.value && element.duration >= 29.8) { time.value=30; limitPreview(); return }
      if (listeningIdentityPending.value && current.value && publicListeningAudio(current.value.audio)
          && element.duration >= 29.8 && element.duration <= 30) {
        error.value='暂时无法确认登录状态，请刷新后重试。'; return
      }
      const part=segment.value
      if(part&&part.track===current.value?.id){
        if(part.loop){element.currentTime=part.start;time.value=part.start;seekVersion.value++;const turn=operation;void element.play().catch(()=>{if(turn===operation){segment.value=null;error.value='暂时无法播放，请点击重试，并检查礼物链接是否有效。'}})}else segment.value=null
        return
      }
      if(repeatOne.value){
        const turn=operation
        try{
          element.currentTime=0;time.value=0;seekVersion.value++;starting.value=true;waitForAudio()
          void element.play().catch((cause:unknown)=>{
            if(turn!==operation||!active())return
            starting.value=false;element.pause();playing.value=false;stopWaiting()
            error.value=cause instanceof Error&&cause.name==='NotAllowedError'?'浏览器暂停了播放，请点击播放继续。':'暂时无法播放，请点击重试，并检查礼物链接是否有效。'
          })
        }catch{
          if(turn===operation&&active()){starting.value=false;element.pause();playing.value=false;stopWaiting();error.value='暂时无法播放，请点击重试，并检查礼物链接是否有效。'}
        }
        return
      }
      if(repeatMode.value==='list')void next(1,true)
      else if(autoAdvance&&hasQueue.value&&queueIndex.value<queue.value.length-1)void next()
    })
    return element
  })
  function adoptGiftPreview(track:PlayableTrack, element:HTMLAudioElement) {
    if (current.value || element.getAttribute('src') !== track.audio || (element.paused && element.currentTime === 0)) return false
    const adopted=pool.acquire(track.audio, element)
    if (adopted !== element) return false
    audio=element
    applyVolume()
    current.value=track
    queue.value=[track]
    autoAdvance=false
    playing.value=!element.paused
    starting.value=!element.paused && element.readyState < 3
    time.value=element.currentTime
    readDuration()
    if (starting.value) waitForAudio()
    return true
  }
  function selectIfEmpty(track: PlayableTrack, knownDuration: number | null) {
    if (current.value) return
    audio = undefined
    current.value = track
    duration.value = knownDuration && Number.isFinite(knownDuration) && knownDuration > 0 ? knownDuration : 0
    setQueue([track], false)
  }
  async function toggle(track:PlayableTrack,fromBeginning=false){
    if (listeningGuest.value && publicListeningAudio(track.audio) && previewLimited.has(track.audio)) {
      if (!same(track)) { audio?.pause(); current.value=track; time.value=30; duration.value=30 }
      limitPreview(true); return
    }
    previewPrompt.value=false;continueFullSong.value=false
    cancelReauth()
    const turn=++operation
    // 仅「可重试」的错误路由到重新授权；code 1/3 与非 CDN 的 code 4 保留原有 load() 手动重试入口。
    const retryable=!!audio&&!!audio.error&&retriable(audio.error.code,audio)
    if(same(track)&&audio&&audio.error&&retryable){
      error.value=''
      if(reauthorize(true))return
    }
    // error 状态下不得退化成暂停，否则「重试播放」按钮会失效。
    if(same(track)&&audio&&!audio.error&&(starting.value||!audio.paused)){starting.value=false;audio.pause();stopWaiting();return}
    if(!same(track))segment.value=null
    stopWaiting();audio?.pause();error.value=''
    // 最近两首保留原生缓冲；关闭后重开、重播和版本对比不主动重置媒体源。
    audio=undefined;current.value=track;playing.value=false;starting.value=true;time.value=0;duration.value=0
    if(!queue.value.some(item=>item.id===track.id&&item.audio===track.audio)){queue.value=[track];autoAdvance=false}
    try{
      const element=pool.acquire(track.audio);audio=element;applyVolume();element.preload='auto'
      if(!element.getAttribute('src'))element.src=listeningAudioUrl(track.audio)
      else if(element.error)element.load()
      if((fromBeginning&&element.currentTime>0)||element.ended||Number.isFinite(element.duration)&&element.currentTime>=element.duration)element.currentTime=0
      if(resumeTime!==undefined&&element.readyState>=1&&listeningSignedIn.value){element.currentTime=Math.min(resumeTime,element.duration||resumeTime);resumeTime=undefined}
      readDuration();time.value=element.currentTime;waitForAudio()
      // 直接在点击处理内调用play，前面不能await整首fetch或其他网络请求。
      const pending=element.play()
      await pending
      if(turn===operation){starting.value=false;stopWaiting()}
    }catch(cause){
      if(turn!==operation)return
      starting.value=false;audio?.pause();playing.value=false;stopWaiting()
      error.value=cause instanceof Error&&cause.name==='NotAllowedError'?'浏览器暂停了播放，请点击播放继续。':error.value||'暂时无法播放，请点击重试，并检查礼物链接是否有效。'
    }
  }
  function updateCover(id:string,cover:string){if(current.value?.id===id)current.value={...current.value,cover};queue.value=queue.value.map(track=>track.id===id?{...track,cover}:track)}
  function updateTitles(titles: ReadonlyMap<string, string>) {
    function renamed(track: PlayableTrack) {
      const title = titles.get(track.id)
      return title && title !== track.title ? { ...track, title,
        ...(track.publication ? {publication:{...track.publication,song:{...track.publication.song,title}}} : {}) } : track
    }
    if (current.value) current.value = renamed(current.value)
    if (queue.value.some(track => titles.has(track.id))) queue.value = queue.value.map(renamed)
  }
  function setQueue(tracks:PlayableTrack[],advance=true){queue.value=[...tracks];autoAdvance=advance}
  async function next(direction=1,fromBeginning=false){
    if(!hasQueue.value)return
    const track=queue.value[(queueIndex.value+direction+queue.value.length)%queue.value.length]
    if(track)await toggle(track,fromBeginning)
  }
  function seek(value:number){restoreSeekGuard=false;clearTimeout(seekGuardTimer);segment.value=null;if(audio&&Number.isFinite(value)&&duration.value>0){try{audio.currentTime=Math.min(duration.value,guestPreview.value?guestPreviewSeconds:duration.value,Math.max(0,value));time.value=audio.currentTime;seekVersion.value++;if(guestPreview.value&&value>=guestPreviewSeconds)limitPreview()}catch{error.value='当前音频暂不支持跳转进度'}}}
  async function playSegment(track:PlayableTrack,start:number,end:number,loop=true){
    if(!Number.isFinite(start)||!Number.isFinite(end)||start<0||end<=start)return
    segment.value=null
    if(!same(track)||!playing.value){const pending=toggle(track),turn=operation;await pending;if(turn!==operation)return}
    if(!same(track)||!playing.value||!audio)return
    readDuration();const until=Math.min(end,duration.value)
    if(start>=until){error.value='这个片段超出了音频实际时长，请调整范围。';return}
    seek(start);segment.value={track:track.id,start,end:until,loop}
  }
  function stopSegment(pause=false){segment.value=null;if(pause){cancelReauth();operation++;starting.value=false;audio?.pause();stopWaiting()}}
  function close(){cancelReauth();operation++;segment.value=null;previewPrompt.value=false;continueFullSong.value=false;resumeTime=undefined;setRepeatMode('default');audio?.pause();if(audio)audio.preload='metadata';current.value=null;queue.value=[];time.value=0;duration.value=0;error.value='';starting.value=false;stopWaiting();playing.value=false}
  /** 身份切换和分享失效彻底释放，与普通收起播放器分开。 */
  function reset(){close();audio=undefined;pool.clear()}
  return {guestPreview,previewPrompt,continueFullSong,dismissPreviewPrompt,rememberListeningResume,volume,muted,setVolume,toggleMute,current,playing,starting,buffering,time,duration,error,hasQueue,tracks,repeatMode,setRepeatMode,repeatOne,toggleRepeat,seekVersion,adoptGiftPreview,selectIfEmpty,toggle,seek,close,reset,setQueue,next,updateCover,updateTitles,segment,playSegment,stopSegment,discoverPlay}
})
