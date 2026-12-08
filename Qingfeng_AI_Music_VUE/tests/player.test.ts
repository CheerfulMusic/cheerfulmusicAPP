import {afterEach,beforeEach,describe,expect,it,vi} from 'vitest'
import {createPinia,setActivePinia} from 'pinia'
import {usePlayer,type PlayableTrack} from '../src/shared/player/store'
import { updateMusicMembership } from '../src/shared/identity/music-membership'
import { recordDiscoverPlay } from '../src/modules/artist/api/artist'

vi.mock('../src/modules/artist/api/artist', () => ({ recordDiscoverPlay: vi.fn(async () => {}) }))
class FakeAudio extends EventTarget {
 static instances:FakeAudio[]=[]
 static nextPlay:Promise<void>|undefined
 static get current(){return this.instances.at(-1)!}
 src='';currentSrc='';preload='';paused=true;ended=false;currentTime=0;duration=18;readyState=3;playbackRate=1;error:{code?:number}|null=null
 play=vi.fn(()=>{this.paused=false;this.ended=false;this.dispatchEvent(new Event('play'));const result=FakeAudio.nextPlay;FakeAudio.nextPlay=undefined;return result||Promise.resolve()})
 pause=vi.fn(()=>{this.paused=true;this.dispatchEvent(new Event('pause'))})
 load=vi.fn(()=>{this.error=null})
 constructor(){super();FakeAudio.instances.push(this)}
 removeAttribute(name:string){if(name==='src')this.src=''}
 getAttribute(name:string){return name==='src'?this.src:null}
}
const track=(id:string):PlayableTrack=>({id,title:id,cover:'/cover.svg',audio:'/api/audio/'+id,provenance:'GENERATED'})
beforeEach(()=>{setActivePinia(createPinia());FakeAudio.instances=[];FakeAudio.nextPlay=undefined;vi.stubGlobal('Audio',FakeAudio);vi.stubGlobal('fetch',vi.fn(()=>new Promise(()=>{})))})
afterEach(()=>{usePlayer().reset();vi.useRealTimers();vi.restoreAllMocks();vi.unstubAllGlobals()})
describe('分段起播与重复试听',()=>{
 it('plays the owner recording without membership and continues seeking across expiry', async () => {
  vi.useFakeTimers()
  const player = usePlayer()
  const song = { ...track('version-a'), audio: '/api/app/works/work-a/audio/version-a' }
  updateMusicMembership(true, null)
  try {
   await player.toggle(song)
   expect(player.playing).toBe(true)
   updateMusicMembership(true, new Date(Date.now() + 1000).toISOString())
   await vi.advanceTimersByTimeAsync(1000)
   player.seek(8)
   FakeAudio.current.dispatchEvent(new Event('timeupdate'))
   expect(player.time).toBe(8)
   expect(player.playing).toBe(true)
   await player.toggle(song)
   expect(player.playing).toBe(false)
   await player.toggle(song)
   expect(player.playing).toBe(true)
   expect(player.error).toBe('')
  } finally {
   updateMusicMembership(false)
  }
 })
 it('counts each public version on confirmed playback, including a queued next song', async () => {
  vi.mocked(recordDiscoverPlay).mockClear()
  const player = usePlayer()
  const first = { ...track('public-one'), publication: { artistId: 'artist', stageName: 'Artist',
    song: { id: 'public-one', version: 1, title: 'First', hasCover: true } } }
  const next = { ...track('public-two'), publication: { ...first.publication,
    song: { id: 'public-two', version: 2, title: 'Next', hasCover: true } } }
  player.setQueue([first, next])
  await player.toggle(first)
  expect(recordDiscoverPlay).not.toHaveBeenCalled()
  FakeAudio.current.dispatchEvent(new Event('playing'))
  FakeAudio.current.dispatchEvent(new Event('playing'))
  await player.next()
  FakeAudio.current.dispatchEvent(new Event('playing'))
  await Promise.resolve()
  expect(vi.mocked(recordDiscoverPlay).mock.calls).toEqual([[first.publication.song], [next.publication.song]])
  expect(player.discoverPlay).toEqual(next.publication)
 })
 it('resumes a stalled public song at its saved position and retries only once', async () => {
  vi.useFakeTimers()
  const player = usePlayer()
  const song = { ...track('one'), audio: '/api/public/artists/artist/songs/song/1/audio' }
  await player.toggle(song)
  const audio = FakeAudio.current
  audio.currentTime = 9
  audio.dispatchEvent(new Event('waiting'))
  await vi.advanceTimersByTimeAsync(15000)
  expect(audio.src).toContain(song.audio + '?reauth=')
  audio.currentTime = 0
  audio.dispatchEvent(new Event('loadedmetadata'))
  expect(audio.currentTime).toBe(9)
  expect(audio.paused).toBe(false)
  audio.dispatchEvent(new Event('waiting'))
  await vi.advanceTimersByTimeAsync(15000)
  expect(audio.paused).toBe(true)
  expect(player.error).toBeTruthy()
 })
 it('点击内同步play，完全不等待fetch整首，更不要求第二次点击',async()=>{const player=usePlayer(),pending=player.toggle(track('one'));expect(FakeAudio.current.play).toHaveBeenCalledTimes(1);expect(FakeAudio.current.src).toBe('/api/audio/one');expect(fetch).not.toHaveBeenCalled();await pending;expect(player.playing).toBe(true)})
 it('自然结束后重播同一实例，不重置媒体源或重新load',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.currentTime=18;a.ended=true;a.paused=true;a.dispatchEvent(new Event('ended'));await player.toggle(track('one'));expect(FakeAudio.instances).toHaveLength(1);expect(a.currentTime).toBe(0);expect(a.load).not.toHaveBeenCalled();expect(fetch).not.toHaveBeenCalled()})
 it('关闭再打开保留当前缓冲，身份reset才释放',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.currentTime=8;player.close();expect(player.current).toBeNull();expect(a.paused).toBe(true);expect(a.src).toBe('/api/audio/one');await player.toggle(track('one'));expect(FakeAudio.instances).toHaveLength(1);expect(a.currentTime).toBe(8);expect(a.load).not.toHaveBeenCalled();player.reset();expect(a.src).toBe('');await player.toggle(track('one'));expect(FakeAudio.instances).toHaveLength(2)})
 it('两版对比保留各自实例和进度',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.currentTime=8;await player.toggle(track('two'));const b=FakeAudio.current;await player.toggle(track('one'));expect(FakeAudio.instances).toHaveLength(2);expect(player.current?.id).toBe('one');expect(a.currentTime).toBe(8);expect(a.paused).toBe(false);expect(b.paused).toBe(true);expect(a.load).not.toHaveBeenCalled()})
 it('后台旧媒体事件不覆盖当前曲目或自动播放',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;await player.toggle(track('two'));a.currentTime=16;a.dispatchEvent(new Event('timeupdate'));a.error={};a.dispatchEvent(new Event('error'));a.dispatchEvent(new Event('ended'));expect(player.current?.id).toBe('two');expect(player.time).toBe(0);expect(player.error).toBe('');expect(player.playing).toBe(true)})
 it('等待起播时再次点击取消意图，旧promise结束也不会再播放',async()=>{let finish!:()=>void;FakeAudio.nextPlay=new Promise<void>(resolve=>{finish=resolve});const player=usePlayer(),pending=player.toggle(track('one'));expect(player.starting).toBe(true);await player.toggle(track('one'));finish();await pending;expect(player.starting).toBe(false);expect(player.playing).toBe(false);expect(FakeAudio.current.paused).toBe(true);expect(FakeAudio.current.play).toHaveBeenCalledTimes(1)})
 it('关闭后旧play完成不重新显示播放器或播放',async()=>{let finish!:()=>void;FakeAudio.nextPlay=new Promise<void>(resolve=>{finish=resolve});const player=usePlayer(),pending=player.toggle(track('one'));player.close();finish();await pending;expect(player.current).toBeNull();expect(player.playing).toBe(false);expect(FakeAudio.current.paused).toBe(true)})
 it('旧播放拒绝不能影响新播放',async()=>{let reject!:(e:Error)=>void;FakeAudio.nextPlay=new Promise<void>((_resolve,no)=>{reject=no});const player=usePlayer(),pending=player.toggle(track('one'));await player.toggle(track('two'));reject(new Error('old failure'));await pending;expect(player.current?.id).toBe('two');expect(player.error).toBe('');expect(player.playing).toBe(true)})
 it('浏览器播放限制给出真实提示，再次点击不重复下载或重置源',async()=>{FakeAudio.nextPlay=Promise.reject(new DOMException('blocked','NotAllowedError'));const player=usePlayer();await player.toggle(track('one'));expect(player.error).toContain('浏览器暂停');await player.toggle(track('one'));expect(player.error).toBe('');expect(FakeAudio.instances).toHaveLength(1);expect(FakeAudio.current.load).not.toHaveBeenCalled();expect(fetch).not.toHaveBeenCalled()})
 it('缓冲恢复与时间推进清除等待，15秒停滞提供重试',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;vi.useFakeTimers();a.dispatchEvent(new Event('waiting'));expect(player.buffering).toBe(true);a.dispatchEvent(new Event('playing'));expect(player.buffering).toBe(false);a.dispatchEvent(new Event('waiting'));a.currentTime=2;a.dispatchEvent(new Event('timeupdate'));expect(player.buffering).toBe(false);a.dispatchEvent(new Event('waiting'));await vi.advanceTimersByTimeAsync(15000);expect(player.error).toContain('等待时间较长');expect(player.playing).toBe(false)})
 it('版本对比禁止自动换版，音乐收藏仍可设置连播',async()=>{const player=usePlayer();player.setQueue([track('one'),track('two')],false);await player.toggle(track('one'));FakeAudio.current.paused=true;FakeAudio.current.dispatchEvent(new Event('ended'));expect(player.current?.id).toBe('one');player.setQueue([track('one'),track('two')]);FakeAudio.current.dispatchEvent(new Event('ended'));await Promise.resolve();expect(player.current?.id).toBe('two')})
 it('元数据更新时长，手动跳转同步歌词并退出循环',async()=>{const player=usePlayer();await player.playSegment(track('one'),3,8);const a=FakeAudio.current;a.currentTime=8.1;a.dispatchEvent(new Event('timeupdate'));expect(a.currentTime).toBe(3);player.seek(12);expect(player.segment).toBeNull();expect(player.time).toBe(12);expect(player.seekVersion).toBeGreaterThan(0);a.duration=20;a.dispatchEvent(new Event('durationchange'));expect(player.duration).toBe(20);player.seek(99);expect(player.time).toBe(20)})
 it('不循环片段到终点暂停，更换封面不中断音频',async()=>{const player=usePlayer();await player.playSegment(track('one'),3,8,false);const a=FakeAudio.current;a.currentTime=8;a.dispatchEvent(new Event('timeupdate'));expect(a.paused).toBe(true);expect(player.segment).toBeNull();await player.toggle(track('one'));player.updateCover('one','/new.jpg');expect(player.current?.cover).toBe('/new.jpg');expect(a.currentTime).toBe(8);expect(a.paused).toBe(false);expect(a.load).not.toHaveBeenCalled()})
 it('更新当前和排队版本的名称，不中断试听或重建音频', async () => {
  const player = usePlayer()
  player.setQueue([track('one'), track('two')], false)
  await player.toggle(track('one'))
  const current = FakeAudio.current
  current.currentTime = 3
  player.updateTitles(new Map([['one', '晚风 · 版本 1'], ['two', '晚风 · 版本 2']]))
  expect(player.current?.title).toBe('晚风 · 版本 1')
  expect(current.currentTime).toBe(3)
  expect(current.paused).toBe(false)
  await player.next()
  expect(player.current?.title).toBe('晚风 · 版本 2')
 })
 it('公开歌曲改名同步分享元数据，并保留正在播放的音频和进度',async()=>{
  const player=usePlayer()
  const published={...track('public-song'),publication:{artistId:'artist',stageName:'歌手',song:{id:'public-song',version:7,title:'原歌名',hasCover:false}}}
  player.setQueue([published],false);await player.toggle(published)
  const audio=FakeAudio.current,source=audio.src;audio.currentTime=23
  player.updateTitles(new Map([['public-song','新歌名']]))
  expect(player.current?.title).toBe('新歌名')
  expect(player.current?.publication?.song.title).toBe('新歌名')
  expect(player.tracks[0]?.publication?.song.version).toBe(7)
  expect(audio.src).toBe(source);expect(audio.currentTime).toBe(23);expect(audio.paused).toBe(false)
 })
 it('解码或权限失败显示错误，非CDN的code=4显式重试才reload',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.error={code:4};a.paused=true;a.dispatchEvent(new Event('error'));expect(player.error).toContain('无法加载');await player.toggle(track('one'));expect(a.load).toHaveBeenCalledTimes(1);expect(a.src).toBe('/api/audio/one');expect(player.error).toBe('');expect(player.playing).toBe(true)})
})
describe('CDN 签名过期的一次性重新授权',()=>{
 it('code=2 自动重授权一次，src 为同源URL+reauth，不load、不新增池实例',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.currentTime=7;a.paused=false;a.error={code:2};a.dispatchEvent(new Event('error'));expect(a.src).toContain('/api/audio/one?reauth=');expect(a.load).not.toHaveBeenCalled();expect(FakeAudio.instances).toHaveLength(1);expect(player.error).toBe('');a.error=null;a.dispatchEvent(new Event('loadedmetadata'));expect(a.currentTime).toBe(7);expect(player.time).toBe(7);expect(a.playbackRate).toBe(1);expect(player.seekVersion).toBe(1)})
 it('恢复期间第二次 error 终止，不出现第二次 reauth',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.error={code:2};a.dispatchEvent(new Event('error'));const first=a.src;a.dispatchEvent(new Event('error'));expect(player.error).toContain('无法加载');expect(a.src).toBe(first);a.error=null;a.dispatchEvent(new Event('loadedmetadata'));expect(a.src).toBe(first)})
 it('code=1/3 与非 CDN 的 code=4 均不自动重授权',async()=>{for(const code of [1,3,4]){setActivePinia(createPinia());FakeAudio.instances=[];const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.error={code};a.dispatchEvent(new Event('error'));expect(a.src).toBe('/api/audio/one');expect(a.load).not.toHaveBeenCalled()}})
 it('CDN 签名可见时 code=4 允许重授权一次',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.currentSrc='https://cdn.example.com/a.mp3?auth_key=x';a.error={code:4};a.dispatchEvent(new Event('error'));expect(a.src).toContain('reauth=');a.error=null;a.dispatchEvent(new Event('loadedmetadata'))})
 it('手动重试对可重试错误路由到重授权而非load',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.error={code:2};await player.toggle(track('one'));expect(a.src).toContain('reauth=');expect(a.load).not.toHaveBeenCalled();a.error=null;a.dispatchEvent(new Event('loadedmetadata'))})
 it('code=3 终态不自动重授权，但手动重试仍走原有load且不退化成暂停',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.paused=false;a.error={code:3};a.dispatchEvent(new Event('error'));expect(a.src).toBe('/api/audio/one');expect(player.error).toContain('无法加载');await player.toggle(track('one'));expect(a.load).toHaveBeenCalledTimes(1);expect(player.playing).toBe(true)})
 it('恢复后 play 被 NotAllowedError 拒绝则不再自动重试',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.paused=false;a.error={code:2};a.dispatchEvent(new Event('error'));const first=a.src;FakeAudio.nextPlay=Promise.reject(new DOMException('blocked','NotAllowedError'));a.error=null;a.dispatchEvent(new Event('loadedmetadata'));await Promise.resolve();await Promise.resolve();expect(player.error).toContain('浏览器暂停');expect(a.src).toBe(first)})
 it('切歌取消进行中的恢复，旧实例的恢复钩子不再生效',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;a.error={code:2};a.dispatchEvent(new Event('error'));const first=a.src;await player.toggle(track('two'));a.dispatchEvent(new Event('loadedmetadata'));expect(a.src).toBe(first);expect(player.current?.id).toBe('two')})
 it('恢复只 bump 一次 seekVersion，随后的 seeked 不重复 bump',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;const before=player.seekVersion;a.currentTime=4;a.error={code:2};a.dispatchEvent(new Event('error'));a.error=null;a.dispatchEvent(new Event('loadedmetadata'));expect(player.seekVersion).toBe(before+1);a.dispatchEvent(new Event('seeked'));expect(player.seekVersion).toBe(before+1)})
 it('恢复 currentTime/playbackRate，另一池实例进度不变',async()=>{const player=usePlayer();await player.toggle(track('one'));const a=FakeAudio.current;await player.toggle(track('two'));const b=FakeAudio.current;b.currentTime=9;await player.toggle(track('one'));a.currentTime=6;a.playbackRate=1.5;a.paused=false;a.error={code:2};a.dispatchEvent(new Event('error'));a.error=null;a.dispatchEvent(new Event('loadedmetadata'));expect(a.currentTime).toBe(6);expect(a.playbackRate).toBe(1.5);expect(b.currentTime).toBe(9);expect(FakeAudio.instances).toHaveLength(2)})
 it('片段循环跨 TTL 重授权后回到片段起点',async()=>{const player=usePlayer();await player.playSegment(track('one'),3,8);const a=FakeAudio.current;a.currentTime=8.5;a.paused=false;a.error={code:2};a.dispatchEvent(new Event('error'));a.error=null;a.dispatchEvent(new Event('loadedmetadata'));expect(a.currentTime).toBe(3);expect(player.segment?.loop).toBe(true)})
 it('不循环片段越过终点后清除片段并保持暂停',async()=>{const player=usePlayer();await player.playSegment(track('one'),3,8,false);const a=FakeAudio.current;a.currentTime=9;a.paused=true;a.error={code:2};a.dispatchEvent(new Event('error'));a.error=null;a.dispatchEvent(new Event('loadedmetadata'));expect(player.segment).toBeNull();expect(a.paused).toBe(true)})
})


describe('推荐音频 OSS 失败时回退',()=>{
 it('新增的哈希命名推荐歌曲在签名失效后重新授权并恢复进度',async()=>{
  const player=usePlayer(),sample={...track('body-language'),provenance:'SAMPLE' as const,audio:'/media/recommendations/body-language-8e59749c37e9-preview-128.mp3'}
  await player.toggle(sample);const audio=FakeAudio.current
  audio.currentTime=7;audio.paused=false;audio.currentSrc=sample.audio;audio.error={code:4};audio.dispatchEvent(new Event('error'))
  expect(audio.src).toContain(sample.audio+'?reauth=');expect(audio.load).not.toHaveBeenCalled()
  audio.error=null;audio.dispatchEvent(new Event('loadedmetadata'))
  expect(audio.currentTime).toBe(7);expect(player.playing).toBe(true);expect(FakeAudio.instances).toHaveLength(1)
  const renewed=audio.src;audio.error={code:4};audio.dispatchEvent(new Event('error'))
  expect(audio.src).toBe(renewed);expect(player.error).toContain('无法加载')
 })
 it('新增推荐歌曲缓冲停滞时只自动刷新一次签名',async()=>{
  const player=usePlayer(),sample={...track('body-language'),audio:'/media/recommendations/body-language-8e59749c37e9-preview-128.mp3'}
  await player.toggle(sample);const audio=FakeAudio.current;vi.useFakeTimers();audio.dispatchEvent(new Event('waiting'))
  await vi.advanceTimersByTimeAsync(15000);expect(audio.src).toContain('?reauth=')
  audio.dispatchEvent(new Event('loadedmetadata'));audio.dispatchEvent(new Event('waiting'))
  await vi.advanceTimersByTimeAsync(15000);expect(player.error).toContain('等待时间较长')
 })
 it('签名过期返回不支持时回退本地并恢复进度',async()=>{const player=usePlayer();const sample={...track('sample'),audio:'/media/sample-red.mp3'};await player.toggle(sample);const a=FakeAudio.current;a.currentTime=7;a.paused=false;a.error={code:4};a.dispatchEvent(new Event('error'));expect(a.src).toContain('/media/sample-red.mp3?reauth=');a.error=null;a.dispatchEvent(new Event('loadedmetadata'));expect(a.currentTime).toBe(7);expect(player.playing).toBe(true)})
 it('等待超时自动回退一次，再次超时提示重试',async()=>{const player=usePlayer();const sample={...track('sample'),audio:'/media/sample-red.mp3'};await player.toggle(sample);const a=FakeAudio.current;vi.useFakeTimers();a.dispatchEvent(new Event('waiting'));await vi.advanceTimersByTimeAsync(15000);expect(a.src).toContain('/media/sample-red.mp3?reauth=');a.dispatchEvent(new Event('loadedmetadata'));a.dispatchEvent(new Event('waiting'));await vi.advanceTimersByTimeAsync(15000);expect(player.error).toContain('等待时间较长');expect(player.playing).toBe(false)})
})


describe('全局音量',()=>{
 beforeEach(()=>{const values=new Map<string,string>();vi.stubGlobal('localStorage',{getItem:(k:string)=>values.get(k)??null,setItem:(k:string,v:string)=>values.set(k,v)})})
 it('滑块写入真实音频，换歌与回到缓冲实例保留音量',async()=>{const p=usePlayer();await p.toggle(track('one'));p.setVolume(0.25);const a=FakeAudio.current as FakeAudio & {volume:number;muted:boolean};expect(a.volume).toBe(0.25);await p.toggle(track('two'));expect((FakeAudio.current as any).volume).toBe(0.25);p.setVolume(0.7);await p.toggle(track('one'));expect(a.volume).toBe(0.7)})
 it('静音保留原音量，滑到零后取消静音恢复可听音量',async()=>{const p=usePlayer();await p.toggle(track('one'));p.setVolume(0.3);p.toggleMute();expect((FakeAudio.current as any).muted).toBe(true);p.toggleMute();expect((FakeAudio.current as any).muted).toBe(false);expect(p.volume).toBe(0.3);p.setVolume(0);p.toggleMute();expect(p.volume).toBe(0.5)})
 it('持久化设置，忽略非法值并限制范围',()=>{const p=usePlayer();p.setVolume(9);expect(p.volume).toBe(1);p.setVolume(-2);expect(p.volume).toBe(0);p.setVolume(NaN);expect(p.volume).toBe(0);p.setVolume(0.45);setActivePinia(createPinia());expect(usePlayer().volume).toBe(0.45)})
})

it('keeps the native gift preview playing at its original position across mount', async () => {
  const player = usePlayer(), song = track('gift'), preview = new FakeAudio()
  preview.src = song.audio
  preview.paused = false
  preview.currentTime = 4
  expect(player.adoptGiftPreview(song, preview as unknown as HTMLAudioElement)).toBe(true)
  expect(player.time).toBe(4)
  expect(player.playing).toBe(true)
  expect(preview.play).not.toHaveBeenCalled()
  expect(preview.load).not.toHaveBeenCalled()
  await player.toggle(song)
  expect(preview.paused).toBe(true)
  expect(FakeAudio.instances).toHaveLength(1)
})
