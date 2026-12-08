import type { SongShareStatus } from '../model/song-sharing'
import type { GenerationPublication } from '../model/generation-recovery'
import type { ReleaseSelection } from '../../artist/api/artist'
import type {LyricsStructure, LyricsTemplateId} from '../model/lyrics-structure'
import { lyricFailureMessage, lyricOutcomeUnknownMessage } from '../model/lyric-recovery'
import { ApiError, currentCreatorId, ensureCreator, requestJson, apiUrl, uploadForm } from '../../../shared/http/api-client'
import { readTextReviews, type TextReview } from '../../../shared/http/text-reviews'
export interface Revision { id: string; workId: string; workVersion: number; title: string; lyrics: string; source: string; confirmed: boolean; createdAt: string; language?: string|null; templateId?: LyricsTemplateId|null; chorusFirst?: boolean|null; customSections?: string[]|null }
export interface LyricsRequestState {status:'NOT_FOUND'|'QUEUED'|'PENDING'|'FAILED'|'SUCCEEDED'|'UNKNOWN';revisionId:string|null;errorCode:string|null}
export const getLyricsRequest = (work:string,key:string) => call<LyricsRequestState>(`app/works/${work}/lyrics/requests/${encodeURIComponent(key)}`)
export interface AudioAsset { id: string; workId: string; origin: 'IMPORTED' | 'GENERATED'; contentType: string; byteSize: number; createdAt: string; sectionEdit?: boolean; generationTaskId?: string | null; note?: string; noteVersion?: number; versionNumber?: number | null; finalizationRequired?: boolean; finalizedTitle?: string | null; discoverTitleLocked?: boolean }
export interface GenerationTask { id: string; revisionId: string; requestKey?:string; status: string; title: string; style?:string; vocalGender?:string; createdAt: string; assetId: string | null; previewAssetId?: string | null; errorCode: string | null; updatedAt: string; nextAttemptAt: string }
export const closeTaskChecking=(work:string,task:string)=>call<GenerationTask>(`app/works/${work}/generations/${task}/close-checking`,'POST',{acknowledge:true})
async function call<T>(path: string, method = 'GET', body?: unknown) { await ensureCreator(); return requestJson<T>(path, method, body) }
export const listRevisions = (work: string) => call<Revision[]>(`app/works/${work}/lyrics`)
export interface RenamedAudio {asset:AudioAsset;work:import('../../studio').Work;titleReview?:TextReview|null}
export async function renameAudioTitle(work:string,asset:string,workVersion:number,previousTitle:string|null,title:string):Promise<RenamedAudio> {
  await ensureCreator()
  const owner=currentCreatorId(), base=`app/works/${encodeURIComponent(work)}`
  try {
    const saved=await requestJson<RenamedAudio>(`${base}/audio/${encodeURIComponent(asset)}/title`,'PUT',{workVersion,previousTitle,title})
    if(owner!==currentCreatorId())throw new ApiError('账号已切换，请刷新后继续。',409,'CREATOR_SESSION_CHANGED')
    return saved
  } catch (cause) {
    if (!(cause instanceof ApiError) || ![0,408,502,504].includes(cause.status) || owner!==currentCreatorId()) throw cause
    // An uncertain write is read back once, never automatically resubmitted.
    try {
      const [saved,recordings]=await Promise.all([requestJson<import('../../studio').Work>(base),requestJson<AudioAsset[]>(`${base}/audio`)])
      const recording=recordings.find(row=>row.id===asset && row.workId===work)
      if (owner===currentCreatorId() && saved.id===work && saved.version>=workVersion && recording
        && (recording.finalizedTitle??saved.title)===title.trim()) {
        const reviews=await readTextReviews(asset).catch(()=>[])
        if (owner===currentCreatorId()) return {asset:recording,work:saved,titleReview:reviews.find(row=>row.kind==='SONG_TITLE')}
      }
    } catch { /* Preserve the original uncertain outcome if the read also fails. */ }
    throw cause
  }
}
export async function generateLyrics(work: string, workVersion: number, requestKey: string, language: string, instructions = '', baseRevisionId?: string, structure?: LyricsStructure, rewriteSource?: string) {
  await ensureCreator()
  const owner = currentCreatorId()
  const rewrite = rewriteSource === undefined ? {} : { rewriteAll: true, sourceLyrics: rewriteSource }
  const initial = await requestJson<Revision | LyricsRequestState>(`app/works/${work}/lyrics/generate`, 'POST', {workVersion, requestKey, language, instructions, baseRevisionId, ...structure, ...rewrite}, 120000, true)
  return finishLyrics(owner, work, requestKey, initial)
}
export async function generatePhotoLyrics(work: string, version: number, key: string, language: string, photos: readonly File[], structure: LyricsStructure) {
  await ensureCreator()
  const owner = currentCreatorId()
  const form = new FormData()
  const partName = photos.length === 1 ? 'photo' : 'photos'
  for (const photo of photos) form.append(partName, photo)
  form.set('workVersion', String(version))
  form.set('requestKey', key)
  form.set('language', language)
  form.set('templateId', structure.templateId)
  form.set('chorusFirst', String(structure.chorusFirst))
  if (structure.templateId === 'CUSTOM') {
    for (const section of structure.customSections) form.append('customSections', section)
  }
  const initial = await uploadForm<Revision | LyricsRequestState>(`app/works/${encodeURIComponent(work)}/lyrics/generate-photo`, form, true)
  return finishLyrics(owner, work, key, initial)
}
async function finishLyrics(owner: string, work: string, key: string, initial: Revision | LyricsRequestState): Promise<Revision> {
  if (owner !== currentCreatorId()) throw new ApiError('账号已切换。', 409, 'LYRICS_REQUEST_PENDING')
  if (!('status' in initial)) return initial
  const deadline = Date.now() + 240_000
  let state = initial
  while (owner === currentCreatorId() && Date.now() < deadline) {
    if (state.status === 'SUCCEEDED' && state.revisionId) return getRevision(work, state.revisionId)
    if (state.status === 'FAILED') throw new ApiError(lyricFailureMessage(state.errorCode) ?? '本次歌词编写未完成，可以重新编写。', 409, state.errorCode ?? 'LYRICS_REQUEST_FAILED')
    if (state.status === 'UNKNOWN') throw new ApiError(lyricOutcomeUnknownMessage, 409, 'LYRICS_REQUEST_PENDING')
    if (state.status === 'NOT_FOUND') break
    await new Promise(resolve => setTimeout(resolve, 2_000 + Math.random() * 1_000))
    if (owner !== currentCreatorId()) break
    state = await getLyricsRequest(work, key)
  }
  throw new ApiError('歌词请求已受理，请刷新查看本次编写状态。', 409, 'LYRICS_REQUEST_PENDING')
}
export const getRevision = (work: string, revision: string) => call<Revision>(`app/works/${work}/lyrics/${revision}`)
export interface Allowance {dailyLimit:number;dailyRemaining:number;concurrentLimit:number;active:number;resetsAt:string;dailyUnlimited?:boolean;concurrentUnlimited?:boolean}
export const getUsage = () => call<{music:Allowance;lyrics:Allowance;cover?:Allowance}>('app/usage')
export interface LyricLine {text:string;start:number;end:number}
export interface PlaybackLyrics {status:'NOT_REQUESTED'|'PREPARING'|'FETCHING'|'READY'|'EMPTY'|'FAILED'|'UNKNOWN'|'REVIEW'|'CANCELLED'|'INSTRUMENTAL';text:string;lines:LyricLine[];canSync:boolean}
export const getPlaybackLyrics = (work:string,asset:string)=>call<PlaybackLyrics>(`app/works/${work}/audio/${asset}/lyrics`)
export async function syncPlaybackLyrics(work:string,asset:string,requestKey:string){await ensureCreator();return requestJson<PlaybackLyrics>(`app/works/${work}/audio/${asset}/lyrics/sync`,'POST',{requestKey},130000)}
export const saveRevision = (work: string, workVersion: number, title: string, lyrics: string, baseRevisionId?: string) => call<Revision>(`app/works/${work}/lyrics`, 'POST', { workVersion, title, lyrics, baseRevisionId })
export type LyricRewriteAction = 'REWRITE' | 'RHYME' | 'COLLOQUIAL' | 'SHORTEN'
export async function rewriteLyricLine(work:string, input:{requestId:string;action:LyricRewriteAction;line:string;context:string;language:string}) {
  await ensureCreator()
  return requestJson<{text:string}>(`app/works/${work}/lyrics/rewrite-line`,'POST',input,35000)
}
export interface LyricRhymeRequest {
  requestId: string
  line: string
  lines: string[]
  lineIndex: number
  referenceIndex?: number
  language: string
  allowNear?: boolean
  allowCrossLanguage?: boolean
  rewriteIfAlreadyRhymes?: boolean
}
export interface LyricRhymeEnding { word: string; sound: string }
export interface LyricRhymeCandidate {
  text: string
  ending: LyricRhymeEnding | null
  match: 'EXACT' | 'NEAR' | 'CROSS_LANGUAGE' | 'SUGGESTED'
  syllables?: number | null
}
export interface LyricRhymeResult {
  status: 'SUGGESTIONS' | 'CHOOSE_REFERENCE' | 'ALREADY_RHYMES' | 'NO_MATCH' | 'UNKNOWN_PRONUNCIATION'
  referenceIndex?: number | null
  reference?: LyricRhymeEnding | null
  original?: LyricRhymeEnding | null
  candidates: LyricRhymeCandidate[]
}
export async function rhymeLyricLine(work: string, input: LyricRhymeRequest) {
  await ensureCreator()
  return requestJson<LyricRhymeResult>(`app/works/${encodeURIComponent(work)}/lyrics/rhyme-line`, 'POST', input, 60000)
}
export interface LyricSelectionInput {requestId: string; workVersion: number; lyrics: string; keptLines: number[]; language: string}
export async function rewriteLyricSelection(work: string, input: LyricSelectionInput) {
  await ensureCreator()
  // One preview can include an initial 85s model call and one bounded repair.
  return requestJson<{lyrics: string}>(`app/works/${encodeURIComponent(work)}/lyrics/rewrite-selection`, 'POST', input, 190000)
}
export const confirmRevision = (work: string, revision: string) => call<Revision>(`app/works/${work}/lyrics/${revision}/confirm`, 'POST', {})
export const saveAudioNote = (work:string,asset:string,note:string,version:number) => call<AudioAsset>(`app/works/${encodeURIComponent(work)}/audio/${encodeURIComponent(asset)}/note`,'PUT',{note,version})
export const deleteAudioVersion = (work:string,asset:string) => call<{deleted:true;assetId:string}>(`app/works/${encodeURIComponent(work)}/audio/${encodeURIComponent(asset)}`,'DELETE')
export const finalizeAudioVersion = (work: string, asset: string, version: number, workVersion: number, title: string) =>
  call<AudioAsset>(`app/works/${encodeURIComponent(work)}/audio/${encodeURIComponent(asset)}/finalize`, 'POST', { version, workVersion, title })
export interface FinalizationPublication {
  requestId: string
  assetId: string
  state: 'WAITING_COVER' | 'PUBLISH_QUEUED' | 'COVER_REJECTED' | 'COVER_CHANGED' | 'RELEASE_CHANGED' | 'PUBLISH_FAILED'
}
const finalizationPublicationPath = (work: string) => `app/works/${encodeURIComponent(work)}/audio/finalize-publication`
export const getFinalizationPublication = (work: string) =>
  call<{ intent: FinalizationPublication | null }>(finalizationPublicationPath(work)).then(result => result.intent)
export const cancelFinalizationPublication = (work: string, requestId: string) =>
  call<{ intent: FinalizationPublication | null }>(`${finalizationPublicationPath(work)}/${encodeURIComponent(requestId)}`, 'DELETE').then(result => result.intent)
export const finalizeAndPublishAudio = (work: string, asset: string, request: {
  version: number; workVersion: number; title: string; requestId: string
  previousAssetId: string | null; previousReleaseVersion: number | null; stageName?: string
}) => call<{ asset: AudioAsset; publication: ReleaseSelection; intent: FinalizationPublication | null }>(
  `app/works/${encodeURIComponent(work)}/audio/${encodeURIComponent(asset)}/finalize-publication`, 'POST', request)
export const listAudio = (work: string) => call<AudioAsset[]>(`app/works/${work}/audio`)
export const listTasks = (work: string) => call<GenerationTask[]>(`app/works/${work}/generations`)
export const submitTask = (work: string, revisionId: string, requestKey: string, publication?: GenerationPublication, useAudioReference?: boolean) => call<GenerationTask>(`app/works/${work}/generations`, 'POST', { revisionId, requestKey, ...(publication?.scope === 'public' ? { publishToDiscover: true, stageName: publication.stageName } : {}), ...(useAudioReference ? { useAudioReference: true } : {}) })
export const audioReferenceAvailable = (work:string) => call<{available:boolean}>(`app/works/${work}/generations/audio-reference`).then(result=>result.available)
export interface GenerationPreflight {workVersion:number;revisionId:string;styleCharacters:number;styleLimit:number;negativeCharacters:number;negativeLimit:number;notice:string}
export const preflightGeneration=(work:string,revisionId:string)=>call<GenerationPreflight>(`app/works/${work}/generations/preflight`,'POST',{revisionId})
export const retryTaskArchive = (work: string, task: string) => call<void>(`app/works/${work}/generations/${task}/retry-archive`, 'POST', {})
export const audioUrl = (work: string, asset: string, download = false, downloadName?: string) => {
  const path = `app/works/${work}/audio/${asset}`
  if (!download) return apiUrl(path)
  const query = new URLSearchParams({ download: 'true' })
  if (downloadName) query.set('downloadName', downloadName)
  return apiUrl(`${path}?${query}`)
}
export const createShare = (work: string, assetId: string, revisionId?: string, workTitle?: string) => call<{ id: string; token: string; songId: string; expiresAt: string }>(`app/works/${work}/shares`, 'POST', { assetId, revisionId, workTitle, publicSong: true })
const versionSharesPath = (work: string, asset: string) => `app/works/${encodeURIComponent(work)}/shares/${encodeURIComponent(asset)}`
export const getSongShareStatus = (work: string, asset: string) => call<SongShareStatus>(versionSharesPath(work, asset))
export interface SongShareVideoStatus { id: string; state: 'PENDING' | 'READY' | 'FAILED' | 'MISSING'; phase?: string }
export async function createSongShareVideo(work: string, asset: string, startMillis: number, full = false, card?: Blob) {
  const path = versionSharesPath(work, asset) + '/video'
  if (!card || full) return call<SongShareVideoStatus>(path, 'POST', { startMillis, ...(full ? { full } : {}) })
  await ensureCreator()
  const form = new FormData()
  form.append('startMillis', String(startMillis))
  form.append('card', card, 'share-card.png')
  return uploadForm<SongShareVideoStatus>(path + '/card', form)
}
export const getSongShareVideo = (work: string, asset: string, id: string) =>
  call<SongShareVideoStatus>(versionSharesPath(work, asset) + '/video/' + encodeURIComponent(id))
export const songShareVideoFile = (work: string, asset: string, id: string) =>
  apiUrl(versionSharesPath(work, asset) + '/video/' + encodeURIComponent(id) + '/file')

const publicStoryPath = (id: string) => 'app/song-listening/' + encodeURIComponent(id) + '/story'
export interface PublicStory { text: string; reviewTarget?: string; review?: import('../../../shared/http/text-reviews').TextReview | null }
export const getPublicStory = (id: string) => call<PublicStory>(publicStoryPath(id))
export const savePublicStory = (id: string, text: string) => call<PublicStory>(publicStoryPath(id), 'PUT', { text })
export const revokeSongShare = (work: string, asset: string) => call<void>(versionSharesPath(work, asset), 'DELETE')
export const revokeShares = (work: string) => call<void>(`app/works/${work}/shares`, 'DELETE')

export const cancelTask=(work:string,task:string)=>call<GenerationTask>(`app/works/${work}/generations/${task}/cancel`,'POST',{})

export const songShareVideoSource = (work: string, asset: string) =>
  apiUrl(versionSharesPath(work, asset) + '/video/source')
