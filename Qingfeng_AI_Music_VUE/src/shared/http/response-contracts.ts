import { isAgentContinuation } from '../../modules/agent/model/conversation'
import { isStripeMethod, validCreditPack, validStripeMethods } from '../../modules/identity/model/stripe-payment-methods'
import { wechatH5MerchantOrigin, wechatH5PaymentUrl } from '../../modules/identity/model/wechat-h5'
import { validCustomLyricSections } from '../../modules/works/model/lyrics-structure'
import { matchesSongShortCode } from '../../modules/works/model/song-sharing'
type Row=Record<string,unknown>
const obj=(v:unknown):v is Row=>!!v&&typeof v==='object'&&!Array.isArray(v)
const str=(v:unknown)=>typeof v==='string'
const text=(v:unknown)=>str(v)&&!!(v as string).trim()
const googleAuthorizationUrl=(v:unknown)=>{
 if(!text(v))return false
 try{const url=new URL(v as string);return url.origin==='https://accounts.google.com'&&url.pathname==='/o/oauth2/v2/auth'&&!url.username&&!url.password&&!url.hash}catch{return false}
}
const logtoAuthorizationUrl=(v:unknown)=>{
 if(!text(v))return false
 try{const url=new URL(v as string);return ['http://localhost:3001','https://auth.cheerfulmusic.com'].includes(url.origin)&&url.pathname==='/oidc/auth'&&!url.username&&!url.password&&!url.hash}catch{return false}
}
const num=(v:unknown)=>typeof v==='number'&&Number.isFinite(v)
const paymentOrder=(v:unknown)=>obj(v)&&text(v.orderId)&&['CREATING','CREATION_UNKNOWN','PENDING','PAID','CANCELLED','FAILED','UNKNOWN'].includes(String(v.status))&&num(v.credits)
 && (v.financialState===undefined||['PAID','REVIEW','REFUNDED','PARTIAL_REFUND'].includes(String(v.financialState)))
 && (v.refundMinor===undefined||Number.isSafeInteger(v.refundMinor)&&Number(v.refundMinor)>=0)
 && (v.paymentReviewRequired===undefined||typeof v.paymentReviewRequired==='boolean')
 && (v.cancellationRequested===undefined||typeof v.cancellationRequested==='boolean')
 && (v.legacyReadOnly===undefined||typeof v.legacyReadOnly==='boolean')
 &&(v.amount===undefined&&v.currency===undefined||num(v.amount)&&Number(v.amount)>0&&text(v.currency))
 &&(v.packageId===undefined||text(v.packageId))&&(v.paymentMethod===undefined||isStripeMethod(v.paymentMethod))
const wechatH5Action = (value: Row) => value.wechatH5Url !== undefined && value.status === 'PENDING'
 && value.checkoutUrl === undefined && value.wechatQrData === undefined && !!wechatH5PaymentUrl(value.wechatH5Url)
 && (value.mobileH5Origin === undefined || !!wechatH5MerchantOrigin(value.mobileH5Origin))
const list=(v:unknown,check:(v:unknown)=>boolean)=>Array.isArray(v)&&v.every(check)
const album=(v:unknown)=>obj(v)&&text(v.id)&&text(v.title)&&str(v.description)&&num(v.version)&&typeof v.published==='boolean'
 &&(v.coverKey===null||text(v.coverKey))&&list(v.tracks,t=>obj(t)&&text(t.id)&&text(t.title)&&num(t.version)&&typeof t.hasCover==='boolean')
const work=(v:unknown)=>obj(v)&&text(v.id)&&num(v.version)&&['recipient','occasion','story','message','style','title','vocalGender'].every(k=>str(v[k]))
const revision=(v:unknown)=>obj(v)&&text(v.id)&&text(v.workId)&&num(v.workVersion)&&str(v.title)&&str(v.lyrics)&&typeof v.confirmed==='boolean'
const asset=(v:unknown)=>obj(v)&&text(v.id)&&text(v.workId)&&['IMPORTED','GENERATED'].includes(String(v.origin))&&num(v.byteSize)&&text(v.contentType)
 &&(v.note===undefined||str(v.note)&&v.note.length<=500)&&(v.noteVersion===undefined||Number.isInteger(v.noteVersion)&&Number(v.noteVersion)>=0)
 &&(v.versionNumber===undefined||v.versionNumber===null||Number.isInteger(v.versionNumber)&&Number(v.versionNumber)>0)
const task=(v:unknown)=>obj(v)&&text(v.id)&&text(v.revisionId)&&['QUEUED','SUBMITTING','RUNNING','SAVING','SUCCEEDED','FAILED','CANCELLED','SUBMISSION_UNKNOWN'].includes(String(v.status))&&str(v.title)
const coverAsset=(v:unknown)=>obj(v)&&text(v.id)&&['UPLOADED','AI','AUTO'].includes(String(v.origin))
const coverEdit=(v:unknown)=>obj(v)&&text(v.id)&&text(v.sourceId)&&text(v.status)
const cover=(v:unknown)=>obj(v)&&num(v.version)&&(v.currentCoverId===null||text(v.currentCoverId))&&list(v.assets,coverAsset)&&list(v.edits,coverEdit)&&typeof v.aiAvailable==='boolean'
const choices=(v:unknown)=>obj(v)&&Object.values(v).every(values=>list(values,text))
const preferences=(v:unknown)=>obj(v)&&v.version===1&&(v.recipeId===null||text(v.recipeId))&&choices(v.choices)&&['AUTO','MALE','FEMALE'].includes(String(v.vocalGender))&&str(v.freeText)&&str(v.negativeText)
export const songReferenceResponse=(v:unknown)=>obj(v)&&text(v.title)&&['zh-CN','en','mixed'].includes(String(v.language))&&preferences(v.preferences)
 &&obj(v.structure)&&v.structure.chorusFirst===false
 &&(v.structure.templateId==='AUTO'||v.structure.templateId==='CUSTOM'&&validCustomLyricSections(v.structure.customSections))
const direction=(v:unknown)=>obj(v)&&preferences(v.preferences)&&num(v.catalogVersion)&&str(v.style)&&str(v.negativeTags)&&str(v.summaryZh)&&str(v.summaryEn)
const hotStat=(v:unknown)=>obj(v)&&text(v.trackId)&&['plays','likes','favorites','comments'].every(k=>num(v[k])&&Number(v[k])>=0)
const nullableText=(v:unknown)=>v===null||str(v)
const artistSong=(v:unknown):v is Row=>obj(v)&&text(v.id)&&Number.isSafeInteger(v.version)&&Number(v.version)>0&&text(v.title)
const publicArtistSong=(v:unknown)=>artistSong(v)&&typeof v.hasCover==='boolean'&&(v.coverVersion===undefined||nullableText(v.coverVersion))&&(v.coverId===undefined||nullableText(v.coverId))
const artistRelease=(v:unknown)=>artistSong(v)&&text(v.workId)&&text(v.assetId)&&nullableText(v.coverId)
  &&(v.onDiscover===undefined||typeof v.onDiscover==='boolean')
const releaseSelection=(v:unknown):v is Row=>obj(v)&&typeof v.profileReady==='boolean'&&typeof v.published==='boolean'
  &&(v.publicId===undefined||nullableText(v.publicId))&&(v.stageName===undefined||str(v.stageName))
  &&(v.song===null||artistRelease(v.song))
  &&(v.reopensSongs===undefined||typeof v.reopensSongs==='boolean')
  &&(v.summitWork===undefined||typeof v.summitWork==='boolean')
const finalizationIntent=(v:unknown)=>v===null||obj(v)&&text(v.requestId)&&text(v.assetId)
  &&['WAITING_COVER','PUBLISH_QUEUED','COVER_REJECTED','COVER_CHANGED','RELEASE_CHANGED','PUBLISH_FAILED'].includes(String(v.state))
const nonnegativeCount=(v:unknown)=>Number.isSafeInteger(v)&&Number(v)>=0
const rhymeEnding=(v:unknown)=>obj(v)&&text(v.word)&&text(v.sound)
const rhymeCandidate=(v:unknown)=>obj(v)&&text(v.text)&&String(v.text).length<=160
  &&!/[\r\n\u0085\u2028\u2029\v\f]/.test(String(v.text))
  &&(v.match==='SUGGESTED'?v.ending==null:rhymeEnding(v.ending)&&['EXACT','NEAR','CROSS_LANGUAGE'].includes(String(v.match)))
  &&(v.syllables==null||nonnegativeCount(v.syllables))
const lyricRhyme=(v:unknown)=>{
  if(!obj(v)||!Array.isArray(v.candidates)||v.candidates.length>3||!v.candidates.every(rhymeCandidate))return false
  if(v.original!=null&&!rhymeEnding(v.original)||v.reference!=null&&!rhymeEnding(v.reference))return false
  if(v.status==='CHOOSE_REFERENCE')return v.referenceIndex==null&&v.reference==null&&v.candidates.length===0
  if(!nonnegativeCount(v.referenceIndex)||Number(v.referenceIndex)>=40)return false
  if(v.status==='UNKNOWN_PRONUNCIATION')return v.candidates.length===0
  if(!rhymeEnding(v.original)||!rhymeEnding(v.reference))return false
  if(v.status==='SUGGESTIONS')return v.candidates.length>0
  return ['ALREADY_RHYMES','NO_MATCH'].includes(String(v.status))&&v.candidates.length===0
}
const discoverSong=(v:unknown)=>obj(v)&&text(v.artistId)&&text(v.stageName)&&publicArtistSong(v.song)&&text(v.publishedAt)
const count=(v:unknown)=>num(v)&&Number.isSafeInteger(v)&&Number(v)>=0
const discoverLikes=(v:unknown)=>obj(v)&&count(v.count)&&typeof v.liked==='boolean'
const discoverComment=(v:unknown)=>obj(v)&&text(v.id)&&str(v.author)&&text(v.text)&&text(v.createdAt)&&typeof v.removable==='boolean'
const discoverComments=(v:unknown)=>obj(v)&&list(v.items,discoverComment)&&(v.nextCursor===null||text(v.nextCursor))
const discoverShelves=(v:unknown)=>obj(v)&&typeof v.listeningDataAvailable==='boolean'
 &&list(v.today,discoverSong)&&list(v.vocal,discoverSong)&&obj(v.genres)
 &&(v.summit===undefined||list(v.summit,discoverSong))
 &&Object.values(v.genres).every(rows=>list(rows,discoverSong))
  &&(v.genre===undefined||str(v.genre))&&(v.plays===undefined||nonnegativeCount(v.plays))
const discoverArtist=(v:unknown)=>obj(v)&&text(v.artistId)&&text(v.stageName)&&nullableText(v.avatarKey)
  &&nonnegativeCount(v.songs)&&nonnegativeCount(v.plays)
const artistFields=(v:unknown):v is Row=>obj(v)&&str(v.stageName)&&str(v.tagline)&&nullableText(v.avatarKey)
  &&nullableText(v.coverKey)&&nullableText(v.featuredReleaseId)
const myArtist=(v:unknown)=>artistFields(v)&&nullableText(v.publicId)&&typeof v.published==='boolean'&&list(v.songs,artistRelease)
const agentReceipt=(v:unknown)=>obj(v)&&text(v.requestKey)&&['QUEUED','RUNNING','WAITING','SUSPENDED'].includes(String(v.status))
const lyricReceipt=(v:unknown)=>obj(v)&&['QUEUED','PENDING','SUCCEEDED','FAILED','UNKNOWN'].includes(String(v.status))&&(v.status!=='SUCCEEDED'||text(v.revisionId))
const agentMessage=(v:unknown)=>obj(v)&&text(v.id)&&text(v.conversationId)&&Number.isInteger(v.seq)&&Number(v.seq)>0&&['user','assistant'].includes(String(v.role))&&['TEXT','TOOL_CARD','PLACEHOLDER'].includes(String(v.kind))&&['PENDING','RUNNING','DONE','FAILED'].includes(String(v.state))&&nullableText(v.contentJson)&&nullableText(v.taskId)&&str(v.createdAt)
const agentCard=(v:unknown)=>obj(v)&&nullableText(v.songId)&&['title','style','lyrics','audioUrl','status'].every(k=>str(v[k]))&&nullableText(v.coverUrl)&&num(v.revision)&&['revisionId','assetId','taskId'].every(k=>v[k]===undefined||nullableText(v[k]))
const agentSnapshot=(v:unknown)=>obj(v)&&(v.continuation===undefined||v.continuation===null||isAgentContinuation(v.continuation))&&list(v.messages,agentMessage)&&(v.songCard===null||agentCard(v.songCard))&&nullableText(v.taskId)&&nullableText(v.action)&&(v.shareUrl===null||typeof v.shareUrl==='string'&&/^\/(?:gift|song)\/[A-Za-z0-9_-]+$/.test(v.shareUrl))&&typeof v.liked==='boolean'
const analyticsCount=(v:unknown)=>num(v)&&Number(v)>=0
const analyticsTotals=(v:unknown)=>obj(v)&&['pv','pageviews','uv','sessions','avgDurationMs','totalDurationMs'].every(k=>analyticsCount(v[k]))
const analyticsDaily=(v:unknown)=>obj(v)&&text(v.d)&&['pv','pageviews','uv','avgDurationMs'].every(k=>analyticsCount(v[k]))
const analyticsPageRow=(v:unknown)=>obj(v)&&text(v.pagePath)&&analyticsCount(v.pv)&&analyticsCount(v.avgDurationMs)&&analyticsCount(v.samples)
const analyticsUserRow=(v:unknown)=>obj(v)&&str(v.creatorId)&&text(v.accountType)&&['name','email','phoneMasked'].every(k=>v[k]===null||str(v[k]))&&['pv','pageviews','avgDurationMs','samples'].every(k=>analyticsCount(v[k]))&&str(v.firstSeen)&&str(v.lastSeen)&&(v.noActivity===undefined||typeof v.noActivity==='boolean')
const analyticsCountryRow=(v:unknown)=>obj(v)&&text(v.country)&&analyticsCount(v.visitors)&&analyticsCount(v.hits)
/**
 * 统计看板：allowed 明确拒绝时不带数据；QUERY_FAILED 只带 error，绝不能被当成 0 展示。
 * 字段缺失或类型不对一律判为非法响应，让前端进入“加载失败”而不是渲染 0。
 */
const analyticsSummaryBody=(v:unknown)=>{
 if(!obj(v)||typeof v.allowed!=='boolean')return false
 if(v.allowed!==true)return true
 if(v.error!==undefined)return text(v.error)&&v.totals===undefined&&v.daily===undefined
 if(v.newUsers!==undefined&&(!Number.isSafeInteger(v.newUsers)||Number(v.newUsers)<0))return false
 if(obj(v.recharge)&&v.recharge.amountsByCurrency!==undefined){
  const amounts=v.recharge.amountsByCurrency
  if(!obj(amounts)||!Object.entries(amounts).every(([currency,amount])=>/^[A-Z]{3}$/.test(currency)&&typeof amount==='number'&&Number.isFinite(amount)))return false
 }
 return analyticsTotals(v.totals)&&list(v.daily,analyticsDaily)&&list(v.pages,analyticsPageRow)&&list(v.users,analyticsUserRow)&&(v.countries===undefined||list(v.countries,analyticsCountryRow))
}
const analyticsAccessBody=(v:unknown)=>obj(v)&&typeof v.allowed==='boolean'&&(v.allowed!==true||str(v.viewer))
const quickCreation=(v:unknown)=>obj(v)&&text(v.id)&&text(v.workId)&&['QUEUED','WRITING','LYRICS_READY','SUBMITTING_MUSIC','MUSIC_QUEUED','SUBMITTING','RUNNING','SAVING','SUBMISSION_UNKNOWN','SUCCEEDED','FAILED','CANCELLED'].includes(String(v.status))&&['revisionId','taskId','errorCode'].every(k=>v[k]===null||text(v[k]))&&typeof v.canRetry==='boolean'&&text(v.createdAt)
export const emptyResponseAllowed=(path:string,method:string)=>method==='DELETE'&&/^app\/artist-albums\/[\w-]+(?:\?version=\d+)?$/.test(path)||method==='DELETE'&&/^app\/works\/[^/]+\/shares(?:\/[^/]+)?$/.test(path)||method==='POST'&&(/^app\/works\/[^/]+\/generations\/[^/]+\/retry-archive$/.test(path)||/^public\/discover\/songs\/[^/]+\/\d+\/play$/.test(path))||method==='GET'&&(/^app\/works\/[^/]+\/generations\/[^/]+\/music-settings$/.test(path)||/^app\/works\/[^/]+\/quick-creations\/latest$/.test(path))
/** 校验应用实际依赖的字段。HTTP 200只代表传输成功，不代表业务结果完整。 */
export function validResponse(path:string,method:string,value:unknown,httpStatus?:number):boolean{
 if(path.split('?')[0]==='public/summit/artists')return method==='GET'&&obj(value)
   &&Number.isSafeInteger(value.total)&&Number(value.total)>=0&&Number.isSafeInteger(value.page)&&Number(value.page)>=1
   &&[8,24].includes(Number(value.pageSize))&&list(value.artists,row=>obj(row)&&text(row.artistId)&&text(row.stageName)
   &&(row.avatarKey===null||text(row.avatarKey))&&Number.isSafeInteger(row.songs)&&Number(row.songs)>0)
   &&(value.artists as unknown[]).length<=Number(value.pageSize)
 if(path==='public/listening/status')return obj(value)&&typeof value.authenticated==='boolean'&&value.previewSeconds===30&&str(value.cdnOrigin)
 if(path==='public/summit/status'||path==='app/summit/check-in')
  return obj(value)&&typeof value.open==='boolean'&&typeof value.qualified==='boolean'
    &&typeof value.awaitingLogin==='boolean'&&typeof value.signedIn==='boolean'
 if(path==='public/summit/scan')return obj(value)&&value.accepted===true
 if(path==='app/summit/work')return work(value)
 const [endpoint,query]=path.split('?')
 path=endpoint!
 if(/^public\/artists\/[^/]+\/summit-certificate$/.test(path))return obj(value)&&(value.certificate===null||obj(value.certificate)&&text(value.certificate.creatorName)&&text(value.certificate.issuedAt))
 if(path==='app/summit/reward/certificate')return obj(value)&&(value.certificate===null||obj(value.certificate)
   &&['id','number','creatorName','songTitle','workId','issuedAt'].every(key=>text((value.certificate as Row)[key]))
   &&typeof value.certificate.acknowledged==='boolean')
 if(path==='app/summit/reward/certificate-acknowledge')return obj(value)&&typeof value.show==='boolean'
 if(path==='app/summit/reward')return obj(value)&&['HIDDEN','PENDING','CLOSED','SOLD_OUT','AWARDED','CLAIMED'].includes(String(value.state))
   &&typeof value.acknowledged==='boolean'&&typeof value.claimOpen==='boolean'
   &&(!['AWARDED','CLAIMED'].includes(String(value.state))||text(value.id)&&text(value.badgeNumber))
 if(path==='app/summit/reward/code')return obj(value)&&typeof value.code==='string'&&/^[0-9]{6}$/.test(value.code)&&text(value.expiresAt)&&text(value.badgeNumber)
 if(path==='app/summit/reward/acknowledge')return obj(value)&&typeof value.show==='boolean'
 if(value==null)return method==='GET'&&/^app\/works\/[^/]+\/quick-creations\/latest$/.test(path)||emptyResponseAllowed(path,method)
 if(/^app\/works\/[^/]+\/quick-creations(?:\/[^/]+(?:\/retry)?)?$/.test(path))return quickCreation(value)
 if(path==='app/analytics/trace-consent')return obj(value)&&(method==='POST'?value.enabled===true&&text(value.token):method==='DELETE'?(value.deleted===true||value.revoked===true&&value.cleanupStatus==='PENDING'):method==='GET'&&typeof value.authorized==='boolean')
 if(path==='public/csrf')return obj(value)&&text(value.token)
 if(path==='app/image-reviews')return method==='GET'&&list(value,row=>obj(row)
   &&['PROFILE_AVATAR','PROFILE_COVER','SONG_COVER','DISTRIBUTION_COVER','ALBUM_COVER'].includes(String(row.kind))
   &&['APPROVED','PENDING','REJECTED','PROCESSING'].includes(String(row.status))
   &&(row.id===undefined||text(row.id))&&(row.message===undefined||str(row.message))
   &&(row.reviewNote===undefined||nullableText(row.reviewNote)))
 if(/^app\/image-reviews\/[\w-]+\/(?:retry|appeal)$/.test(path))return method==='POST'&&obj(value)&&text(value.id)
   &&['PROFILE_AVATAR','PROFILE_COVER','SONG_COVER','DISTRIBUTION_COVER','ALBUM_COVER'].includes(String(value.kind))
   &&['APPROVED','PENDING','REJECTED','PROCESSING'].includes(String(value.status))&&str(value.message)
   &&typeof value.canRetry==='boolean'&&typeof value.canAppeal==='boolean'
 if(path==='app/text-reviews')return method==='GET'&&list(value,row=>obj(row)
   &&['ARTIST_NAME','ARTIST_BIO','SONG_TITLE','SONG_DESCRIPTION','ALBUM_TITLE','ALBUM_DESCRIPTION','SONG_STORY'].includes(String(row.kind))
   &&['APPROVED','PENDING','REJECTED','PROCESSING'].includes(String(row.status))&&text(row.id)&&str(row.message))
 if(path==='app/artist-profile/text-reviews')return method==='GET'&&list(value,row=>obj(row)
   &&['ARTIST_NAME','ARTIST_BIO'].includes(String(row.kind))&&['APPROVED','PENDING','REJECTED','PROCESSING'].includes(String(row.status))
   &&(row.note===undefined||nullableText(row.note)))
 if(/^app\/text-reviews\/[\w-]+\/(?:retry|appeal)$/.test(path))return method==='POST'&&obj(value)&&text(value.id)
   &&['ARTIST_NAME','ARTIST_BIO','SONG_TITLE','SONG_DESCRIPTION','ALBUM_TITLE','ALBUM_DESCRIPTION','SONG_STORY'].includes(String(value.kind))
   &&['APPROVED','PENDING','REJECTED','PROCESSING'].includes(String(value.status))&&str(value.message)
   &&typeof value.canRetry==='boolean'&&typeof value.canAppeal==='boolean'
 if(/^public\/discover\/songs\/[^/]+\/\d+$/.test(path))return method==='GET'&&obj(value)&&discoverSong(value.release)
   &&(value.durationSeconds===null||num(value.durationSeconds))&&str(value.lyrics)&&str(value.description)
   &&typeof value.signedIn==='boolean'&&typeof value.canEditDescription==='boolean'&&discoverLikes(value.likes)
   &&(value.communityAvailable===undefined||typeof value.communityAvailable==='boolean')
   &&count(value.commentCount)&&discoverComments(value.comments)
 if(/^public\/discover\/songs\/[^/]+\/\d+\/comments$/.test(path))return method==='GET'&&discoverComments(value)
 if(/^app\/discover\/songs\/[^/]+\/\d+\/like$/.test(path))return method==='PUT'&&discoverLikes(value)
 if(/^app\/discover\/songs\/[^/]+\/\d+\/comments\/[^/]+$/.test(path))return obj(value)&&count(value.count)
   &&(method==='DELETE'||method==='PUT'&&discoverComment(value.comment))
 if(/^app\/discover\/songs\/[^/]+\/\d+\/description$/.test(path))return method==='PUT'&&obj(value)&&str(value.text)
 if(path==='app/avatar')return ['GET','POST'].includes(method)&&obj(value)&&((value.imageUrl===null&&value.version===null)||(value.imageUrl==='/api/app/avatar/image'&&text(value.version)))
 if(path==='app/avatar/generation/latest')return method==='GET'&&obj(value)&&typeof value.available==='boolean'&&['NONE','SUBMITTING','RUNNING','SUCCEEDED','FAILED','UNKNOWN','SUPERSEDED'].includes(String(value.status))&&(value.status==='NONE'?value.id===null:text(value.id))
 if(path==='public/invite/status')return method==='GET'&&obj(value)&&typeof value.enabled==='boolean'&&typeof value.admitted==='boolean'&&str(value.csrfToken)&&str(value.expiresAt)
 if(path==='public/invite/enter')return method==='POST'&&obj(value)&&value.admitted===true
 if(path==='app/inspiration/rewrite')return obj(value)&&text(value.text)&&(value.text as string).length<=4000
 if(path==='app/agent/reference')return method==='POST'&&obj(value)&&text(value.style)&&str(value.mood)&&num(value.tempo)&&Number(value.tempo)>=0&&typeof value.tempoVerified==='boolean'&&list(value.inferredInstrumentation,text)&&list(value.negativeTags,text)&&text(value.summary)&&['AI','RULE'].includes(String(value.source))
 if(path==='app/agent/conversations/current')return method==='GET'&&obj(value)&&text(value.id)&&nullableText(value.currentWorkId)
 if(/^app\/agent\/conversations\/[^/]+\/state$/.test(path))return method==='GET'&&agentSnapshot(value)
 if(/^app\/agent\/conversations\/[^/]+\/messages$/.test(path))return method==='GET'?list(value,agentMessage):method==='POST'&&(httpStatus===202?agentReceipt(value):agentSnapshot(value))
 if(/^app\/agent\/conversations\/[^/]+\/messages\/[^/]+\/result$/.test(path))return method==='GET'&&(httpStatus===202?agentReceipt(value):agentSnapshot(value))
 if(/^app\/agent\/conversations\/[^/]+(?:\/reset)?$/.test(path))return ['POST','DELETE'].includes(method)&&obj(value)&&value.cleared===true
 if(path==='app/welcome')return obj(value)&&typeof value.show==='boolean'&&Number.isSafeInteger(value.amount)&&(value.show?Number(value.amount)>0:value.amount===0)
 if(path==='public/session')return obj(value)&&text(value.creatorId)&&(value.associatedGuestCreatorId===undefined||text(value.associatedGuestCreatorId))
 if(path==='public/session/logout')return method==='POST'&&obj(value)&&value.loggedOut===true
 if(path==='public/auth/google/status')return method==='GET'&&obj(value)&&typeof value.enabled==='boolean'&&typeof value.authenticated==='boolean'&&(!value.authenticated||value.enabled)&&['email','name'].every(k=>!(k in value)||str(value[k]))
 if(path==='public/auth/google/start')return method==='POST'&&obj(value)&&googleAuthorizationUrl(value.authorizationUrl)
 if(path==='public/auth/native/status')return method==='GET'&&obj(value)&&['emailPasswordEnabled','passwordResetEnabled','emailCodeEnabled','phoneEnabled','phoneInternationalEnabled','authenticated'].every(k=>typeof value[k]==='boolean')&&['email','phoneMasked','name'].every(k=>!(k in value)||str(value[k]))
   &&(value.phoneAllowedRegions===undefined||list(value.phoneAllowedRegions,r=>str(r)&&/^[A-Z]{2}$/.test(r as string)))
 if(path==='public/auth/native/code')return method==='POST'&&obj(value)&&value.sent===true&&num(value.resendAfter)&&Number(value.resendAfter)>=0&&Number(value.resendAfter)<=3600
 if(path==='public/auth/native/google/link' && method==='GET')return obj(value)&&Object.keys(value).length===1&&typeof value.email==='string'&&text(value.email)&&value.email.length<=254
 if(['public/auth/native/password/sign-in','public/auth/native/register','public/auth/native/email/sign-in','public/auth/native/phone/sign-in','public/auth/native/google/link'].includes(path))return method==='POST'&&obj(value)&&value.authenticated===true
 if(path==='public/auth/native/password/reset')return method==='POST'&&obj(value)&&value.reset===true
 if(path==='public/auth/logto/status')return method==='GET'&&obj(value)&&typeof value.enabled==='boolean'&&typeof value.authenticated==='boolean'&&['emailEnabled','phoneEnabled','appleEnabled'].every(k=>!(k in value)||typeof value[k]==='boolean')&&['email','name','phoneMasked'].every(k=>!(k in value)||str(value[k]))
 if(path==='public/auth/logto/start')return method==='POST'&&obj(value)&&logtoAuthorizationUrl(value.authorizationUrl)
 if(path==='public/system/info'||path==='public/system/photo-preview')return obj(value)&&text(value.name)&&text(value.version)&&obj(value.capabilities)&&['lyricsGeneration','musicGeneration','giftSharing','workPersistence'].every(k=>typeof (value.capabilities as Row)[k]==='boolean')
 if(path==='public/hot-songs')return method==='GET'&&obj(value)&&list(value.songs,hotStat)
 if(/^public\/artists\/[^/]+$/.test(path))return method==='GET'&&artistFields(value)&&list(value.songs,publicArtistSong)
 if(path==='public/discover')return method==='GET'&&(
   obj(value)&&typeof value.hasMore==='boolean'&&list(value.songs,discoverSong)
     &&(value.artists===undefined||list(value.artists,discoverArtist))
   || new URLSearchParams(query).get('view')==='shelves'&&discoverShelves(value))
 if(path==='app/artist-profile'||path==='app/artist-profile/visibility')return myArtist(value)
 if(/^app\/artist-profile\/releases\/[^/]+(?:\/publication)?$/.test(path)){
  const unified=path.endsWith('/publication')
  if(!unified&&method==='DELETE')return myArtist(value)
  if(!unified&&method==='PUT')return artistRelease(value)
  return (unified?['PUT','POST','DELETE'].includes(method):method==='GET')
    &&releaseSelection(value)
    &&(!unified||typeof value.publicationPending==='boolean')
 }
 if(/^app\/artist-profile\/releases\/[^/]+\/discover$/.test(path))
  return method==='DELETE'?myArtist(value):method==='PUT'&&artistRelease(value)&&obj(value)&&value.onDiscover===true
 if(/^public\/hot-songs\/[^/]+\/play$/.test(path))return method==='POST'&&hotStat(value)
 if(/^public\/hot-songs\/[^/]+\/creation-reference$/.test(path))return method==='GET'&&songReferenceResponse(value)
 if(path==='app/analytics/phone-users')return method==='GET'&&obj(value)&&typeof value.allowed==='boolean'&&
  (!value.allowed||(value.error==='QUERY_FAILED'&&value.users===undefined)||list(value.users,u=>obj(u)&&
   text(u.creatorId)&&text(u.accountType)&&(u.name===null||str(u.name))&&str(u.phoneMasked)&&/^\*{4}[0-9]{4}$/.test(u.phoneMasked)))
 if(path==='app/analytics/country-users')return method==='GET'&&obj(value)&&typeof value.allowed==='boolean'&&
  (!value.allowed||(value.error==='QUERY_FAILED'&&value.users===undefined)||list(value.users,u=>obj(u)&&
   (u.creatorId===null||str(u.creatorId))&&text(u.accountType)&&(u.name===null||str(u.name))&&
   (u.email===null||str(u.email))&&(u.phoneMasked===null||str(u.phoneMasked))&&num(u.hits)&&text(u.lastSeen)))
 if(path==='app/analytics/page-users')return method==='GET'&&obj(value)&&typeof value.allowed==='boolean'&&(value.allowed!==true||(num(value.days)&&text(value.pagePath)&&list(value.users,u=>obj(u)&&text(u.creatorId)&&text(u.accountType)&&(u.name===null||str(u.name))&&(u.email===null||str(u.email))&&(u.phoneMasked===null||str(u.phoneMasked))&&num(u.avgDurationMs)&&num(u.samples)&&Number(u.samples)>=0)))
 if(path==='app/analytics/access')return method==='GET'&&analyticsAccessBody(value)
 if(path==='app/analytics/summary')return method==='GET'&&analyticsSummaryBody(value)
 if(path==='app/analytics/user-pages')return method==='GET'&&obj(value)&&typeof value.allowed==='boolean'&&(value.allowed!==true||(num(value.days)&&text(value.creatorId)&&list(value.pages,u=>obj(u)&&text(u.pagePath)&&num(u.avgDurationMs)&&num(u.samples)&&Number(u.samples)>=0)))
 if(path==='app/artist-albums'||/^public\/artists\/[^/]+\/albums$/.test(path))return method==='GET'&&list(value,album)
 if(/^app\/artist-albums\/[^/?]+$|^public\/artists\/[^/]+\/albums\/[^/]+$/.test(path))return album(value)
 if(/^app\/song-listening\/[A-Za-z0-9_-]{43}\/story$/.test(path))return ['GET','PUT'].includes(method)&&obj(value)&&str(value.text)
 if(path==='app/hot-songs/reactions')return method==='GET'&&obj(value)&&list(value.liked,text)&&list(value.favorited,text)
 if(/^app\/hot-songs\/[^/]+\/(?:like|favorite)$/.test(path))return ['POST','DELETE'].includes(method)&&obj(value)&&hotStat(value.stat)&&typeof value.liked==='boolean'&&typeof value.favorited==='boolean'
 if(path.split('?')[0]==='app/membership/bills')return method==='GET'&&obj(value)&&typeof value.hasMore==='boolean'&&list(value.items,b=>obj(b)&&text(b.id)&&text(b.kind)&&text(b.plan)&&num(b.amountMinor)&&num(b.credits)&&text(b.currency)&&text(b.state)&&num(b.refundMinor)&&text(b.createdAt)&&(b.startsAt===null||text(b.startsAt))&&(b.endsAt===null||text(b.endsAt)))
 if(path==='app/paypal/membership/resume-renewal')return method==='POST'&&obj(value)&&text(value.checkoutId)&&text(value.checkoutUrl)
 if(path==='app/membership/passes')return method==='POST'&&obj(value)&&text(value.orderId)&&text(value.checkoutUrl)
 if(path==='app/wechat/quote')return method==='POST'&&obj(value)&&text(value.quoteId)&&['MONTH','TOPUP','UPGRADE'].includes(String(value.kind))
  &&['usdMinor','cnyMinor','credits'].every(k=>Number.isSafeInteger(value[k])&&Number(value[k])>0)
  &&num(value.exchangeRate)&&Number(value.exchangeRate)>0&&text(value.rateAt)&&text(value.expiresAt)&&value.rateSource==='https://www.exchangerate-api.com'
  &&(value.mobileH5Available===undefined||typeof value.mobileH5Available==='boolean')
  &&(value.mobileH5Origin===undefined||value.mobileH5Available===true&&!!wechatH5MerchantOrigin(value.mobileH5Origin))
 if(path==='app/wechat/checkout')return method==='POST'&&obj(value)&&text(value.orderId)
  &&(value.wechatH5Url!==undefined?wechatH5Action(value):(text(value.checkoutUrl)||value.status==='PAID'
   ||paymentOrder(value)&&(value.wechatQrData===undefined||value.status==='PENDING'&&text(value.wechatQrData)&&String(value.wechatQrData).length<=2048&&text(value.qrExpiresAt)&&Number.isFinite(Date.parse(String(value.qrExpiresAt))))))
 if(path==='app/stripe/membership/upgrade/quote') {
  if(method!=='POST'||!obj(value)||!Number.isSafeInteger(value.amountMinor)||!Number.isSafeInteger(value.baseAmountMinor)||Number(value.amountMinor)<=0||Number(value.baseAmountMinor)<=0)return false
  if(value.taxIncluded===true)return value.amountMinor===value.baseAmountMinor
    &&(value.taxMinor===undefined?value.pending===true:Number.isSafeInteger(value.taxMinor)&&Number(value.taxMinor)>=0&&Number(value.taxMinor)<=Number(value.amountMinor))
  return (value.taxIncluded===undefined||value.taxIncluded===false)
    &&(value.taxMinor===undefined?value.taxIncluded===false&&value.pending===true&&Number(value.amountMinor)>=Number(value.baseAmountMinor)
      :Number.isSafeInteger(value.taxMinor)&&Number(value.taxMinor)>=0&&Number(value.amountMinor)===Number(value.baseAmountMinor)+Number(value.taxMinor))
 }
 if(path==='app/stripe/membership/pricing/check')return method==='POST'&&obj(value)&&typeof value.available==='boolean'
 if(/^app\/stripe\/membership\/upgrade\/[^/]+\/cancel$/.test(path))return method==='POST'&&obj(value)&&obj(value.result)&&['CLOSED','PAID','CANCEL_REQUESTED','MANUAL'].includes(String(value.result.state))&&obj(value.membership)&&typeof value.membership.available==='boolean'
 if(path.split('?')[0]==='app/credits/history')return method==='GET'&&obj(value)&&Number.isSafeInteger(value.balance)
  &&obj(value.summary)&&['charged','returned','spent'].every(k=>Number.isSafeInteger((value.summary as Record<string,unknown>)[k]))
  &&Number.isSafeInteger(value.total)&&Number(value.total)>=0&&Number.isSafeInteger(value.page)&&Number(value.page)>=0&&value.pageSize===20
  &&(value.nextCursor===null||typeof value.nextCursor==='string'&&/^[A-Za-z0-9_-]{1,200}$/.test(value.nextCursor))
  &&Array.isArray(value.items)&&value.items.length<=20&&value.items.every(v=>obj(v)&&typeof v.id==='string'&&/^[a-f0-9]{64}$/.test(v.id)
    &&['MUSIC','LYRICS','REWRITE','DOWNLOAD','COVER','TIMING','VIDEO','AVATAR','ASSISTANT','OTHER','INCOME','ADJUSTMENT','TOPUP','GIFT','MEMBERSHIP','REFUND'].includes(String(v.kind))
    &&['COMPLETED','PROCESSING','REFUNDED','REFUND_PENDING','RECORDED','SCHEDULED','ACTIVE','EXPIRED','UNAVAILABLE','ACTION_REQUIRED'].includes(String(v.status))
    &&['availableFrom','availableUntil'].every(k=>v[k]===null||typeof v[k]==='string'&&Number.isFinite(Date.parse(v[k] as string)))
    &&['amount','charged','returned'].every(k=>Number.isSafeInteger(v[k]))&&Number(v.charged)>=0&&Number(v.returned)>=0
    &&typeof v.createdAt==='string'&&Number.isFinite(Date.parse(v.createdAt))&&(v.returnedAt===null||typeof v.returnedAt==='string'&&Number.isFinite(Date.parse(v.returnedAt)))
    &&(v.workId===null||typeof v.workId==='string'&&/^[a-f0-9-]{36}$/i.test(v.workId))&&(v.workTitle===null||typeof v.workTitle==='string')&&typeof v.workDeleted==='boolean')
 if(path==='app/credits')return method==='GET'&&obj(value)&&typeof value.enabled==='boolean'&&num(value.balance)&&num(value.musicCost)
 if(path==='app/referrals')return method==='GET'&&obj(value)&&text(value.code)
 if(path==='app/referrals/accept')return method==='POST'&&obj(value)&&value.accepted===true
 if(path==='app/payments/catalog'||path==='app/paypal/catalog'||path==='app/stripe/catalog')return method==='GET'&&obj(value)&&typeof value.enabled==='boolean'&&list(value.packages,validCreditPack)&&(path!=='app/stripe/catalog'||value.paymentMethods===undefined||validStripeMethods(value.paymentMethods))
 if(/^app\/stripe\/membership\/checkout\/[^/]+\/cancel$/.test(path))
  return method==='POST'&&obj(value)&&typeof value.cancelled==='boolean'&&obj(value.membership)&&typeof value.membership.available==='boolean'
 if(path==='app/paypal/sdk-config')return method==='GET'&&obj(value)&&typeof value.enabled==='boolean'&&str(value.clientId)&&['sandbox','production'].includes(String(value.environment))&&(!value.enabled||text(value.clientId))
 if(['app/payments/orders','app/paypal/orders','app/stripe/orders'].includes(path.split('?')[0]!))return method==='POST'?obj(value)&&text(value.orderId)&&text(value.checkoutUrl)&&(path!=='app/paypal/orders'||value.paypalOrderId===undefined||text(value.paypalOrderId)):method==='GET'&&obj(value)&&(value.hasMore===undefined||typeof value.hasMore==='boolean')&&list(value.orders,o=>paymentOrder(o)&&obj(o)&&text(o.createdAt))
 if(/^app\/(payments|paypal|stripe)\/orders\/[^/]+$/.test(path))return method==='GET'&&paymentOrder(value)
 if(/^app\/stripe\/orders\/[^/]+\/cancel$/.test(path))return method==='POST'&&paymentOrder(value)
 if(/^app\/stripe\/orders\/[^/]+\/resume$/.test(path))return method==='POST'&&obj(value)&&text(value.orderId)
  &&(value.wechatH5Url!==undefined?wechatH5Action(value):(['PAID','CANCELLED'].includes(String(value.status))||text(value.checkoutUrl)||paymentOrder(value)))
 if(/^app\/paypal\/orders\/[^/]+\/resume$/.test(path))return method==='POST'&&obj(value)&&text(value.orderId)&&(['APPROVED','PAID','CANCELLED'].includes(String(value.status))||value.status==='CHECKOUT'&&text(value.checkoutUrl)||value.status==='PENDING'&&value.paymentReviewRequired===true&&paymentOrder(value))
 if(/^app\/paypal\/orders\/[^/]+\/(capture|close)$/.test(path))return method==='POST'&&paymentOrder(value)
 if(path==='app/usage')return obj(value)&&['music','lyrics'].every(k=>obj(value[k])&&num((value[k] as Row).dailyRemaining)&&num((value[k] as Row).active))
 if(path==='app/music-settings/catalog')return obj(value)&&num(value.version)&&list(value.groups,g=>obj(g)&&text(g.id)&&str(g.zh)&&str(g.en)&&num(g.max)&&list(g.options,o=>obj(o)&&text(o.id)&&str(o.zh)&&str(o.en)&&str(o.prompt)))&&list(value.recipes,r=>obj(r)&&text(r.id)&&str(r.zh)&&str(r.en)&&choices(r.choices))
 if(path==='app/music-settings/simplify')return obj(value)&&(method==='GET'?typeof value.available==='boolean':text(value.original)&&text(value.text)&&String(value.text).length<=300)
 if(path==='app/music-settings/preview'||/\/music-settings\/preview$/.test(path)||/\/generations\/[^/]+\/music-settings$/.test(path))return direction(value)
 if(/\/generations\/preflight$/.test(path))return method==='POST'&&obj(value)&&num(value.workVersion)&&text(value.revisionId)&&['styleCharacters','styleLimit','negativeCharacters','negativeLimit'].every(k=>num(value[k]))&&Number(value.styleCharacters)<=Number(value.styleLimit)&&Number(value.negativeCharacters)<=Number(value.negativeLimit)&&str(value.notice)
 if(/\/generations\/audio-reference$/.test(path))return method==='GET'&&obj(value)&&typeof value.available==='boolean'
 if(/\/music-settings$/.test(path))return obj(value)&&work(value.work)&&(value.direction===null||direction(value.direction))
   &&(value.photoInspiration==null||obj(value.photoInspiration)&&text(value.photoInspiration.summary)&&text(value.photoInspiration.arrangement))
 if(path==='app/works')return method==='GET'?list(value,work):work(value)
 if(path==='app/works/library')return list(value,v=>obj(v)&&work(v.work)&&text(v.status))
 if(/^app\/works\/[^/]+$/.test(path)){
  if(method!=='DELETE')return work(value)
  // 兼容已发布旧接口返回被删除作品的形状，且必须与请求作品一致。
  let id:string;try{id=decodeURIComponent(path.slice('app/works/'.length))}catch{return false}
  return obj(value)&&(value.deleted===true||work(value)&&value.id===id)
 }
 if(/\/section-context$/.test(path))return obj(value)&&typeof value.available==='boolean'&&Array.isArray(value.lines)&&(!value.available||str(value.lyrics)&&num(value.duration))
 if(/\/section-edits$/.test(path))return method==='GET'?list(value,v=>obj(v)&&text(v.taskId)&&text(v.status)&&str(v.replacementLyrics)):task(value)
 if(/\/lyrics\/requests\//.test(path))return obj(value)&&['NOT_FOUND','QUEUED','PENDING','FAILED','SUCCEEDED','UNKNOWN'].includes(String(value.status))&&(value.status!=='SUCCEEDED'||text(value.revisionId))
 if(/\/lyrics\/rewrite-line$/.test(path))return method==='POST'&&obj(value)&&text(value.text)&&String(value.text).length<=160&&!/[\r\n\u2028\u2029]/.test(String(value.text))
 if(/^app\/works\/[^/]+\/lyrics\/rhyme-line$/.test(path))return method==='POST'&&lyricRhyme(value)
 if(/\/lyrics\/rewrite-selection$/.test(path))return method==='POST'&&obj(value)&&text(value.lyrics)&&String(value.lyrics).length<=12000
 if(/^public\/hot-songs\/[a-z0-9-]+\/lyrics$/.test(path)||/\/audio\/[^/]+\/lyrics(?:\/sync)?$/.test(path)
   ||/^public\/discover\/songs\/[^/]+\/\d+\/lyrics$/.test(path)||/^public\/artists\/[^/]+\/songs\/[^/]+\/\d+\/(?:profile-)?lyrics$/.test(path))
   return obj(value)&&text(value.status)&&str(value.text)&&list(value.lines,v=>obj(v)&&str(v.text)&&num(v.start)&&num(v.end))&&typeof value.canSync==='boolean'
 if(/\/lyrics\/generate(?:-photo)?$/.test(path)&&method==='POST')return httpStatus===202?lyricReceipt(value):revision(value)
 if(/\/lyrics(?:\/[^/]+(?:\/confirm)?)?$/.test(path)||/\/lyrics\/generate$/.test(path))return method==='GET'&&path.endsWith('/lyrics')?list(value,revision):revision(value)
  if(/^app\/works\/[^/]+\/audio\/[^/]+\/title$/.test(path))return method==='PUT'&&obj(value)&&asset(value.asset)&&obj(value.asset)&&work(value.work)&&obj(value.work)
    &&value.asset.id===path.split('/').at(-2)&&value.work.id===path.split('/')[2]&&value.asset.workId===value.work.id
    &&(value.asset.finalizedTitle===null||text(value.asset.finalizedTitle))
    &&(value.titleReview==null||obj(value.titleReview)&&value.titleReview.kind==='SONG_TITLE'
      &&['APPROVED','PENDING','REJECTED','PROCESSING'].includes(String(value.titleReview.status))&&text(value.titleReview.id)&&str(value.titleReview.message))
 if(/\/audio\/[^/]+\/note$/.test(path))return method==='PUT'&&asset(value)&&obj(value)&&str(value.note)&&num(value.noteVersion)&&value.id===path.split('/').at(-2)
 if(/^app\/works\/[^/]+\/audio\/finalize-publication(?:\/[^/]+)?$/.test(path))
  return ['GET','DELETE'].includes(method)&&obj(value)&&finalizationIntent(value.intent)
 if(/^app\/works\/[^/]+\/audio\/[^/]+\/finalize-publication$/.test(path))
  return method==='POST'&&obj(value)&&asset(value.asset)&&obj(value.asset)&&text(value.asset.finalizedTitle)
    &&value.asset.id===path.split('/').at(-2)&&releaseSelection(value.publication)&&finalizationIntent(value.intent)
 if(/^app\/works\/[^/]+\/audio\/[^/]+$/.test(path)&&method==='DELETE')return obj(value)&&value.deleted===true&&value.assetId===path.split('/').at(-1)
 if(/\/audio\/selection$/.test(path))return obj(value)&&num(value.version)&&(value.assetId===null?value.asset===null:asset(value.asset)&&obj(value.asset)&&value.asset.id===value.assetId)
 if(/\/audio$/.test(path))return method==='GET'?list(value,asset):asset(value)
 if(/\/generations(?:\/[^/]+\/(?:cancel|close-checking))?$/.test(path))return method==='GET'?list(value,task):task(value)
 if(/\/covers\/edits$/.test(path))return coverEdit(value)
 if(/\/covers\/selection$/.test(path))return cover(value)
 if(/\/covers$/.test(path))return method==='GET'?cover(value):coverAsset(value)
 if (/^app\/works\/[^/]+\/shares\/[^/]+\/video(?:\/[a-f0-9]{64})?$/.test(path)) {
  return obj(value) && typeof value.id === 'string' && /^[a-f0-9]{64}$/.test(value.id) &&
    ['PENDING', 'READY', 'FAILED', 'MISSING'].includes(String(value.state)) &&
    (method === 'POST' ? path.endsWith('/video') : method === 'GET' && value.id === path.split('/').at(-1))
 }
 if (/^app\/works\/[^/]+\/shares\/[^/]+$/.test(path) && method === 'GET') {
  if (!obj(value) || !Number.isSafeInteger(value.views) || Number(value.views) < 0 ||
      !Number.isSafeInteger(value.plays) || Number(value.plays) < 0) return false
  if (value.status !== 'SHAREABLE') return ['PRIVATE','REVOKED','EXPIRED'].includes(String(value.status)) && value.card === null
  const card = value.card
  return obj(card) && typeof card.songId === 'string' && /^[A-Za-z0-9_-]{43}$/.test(card.songId) &&
    (card.shortCode === undefined || card.shortCode === null || matchesSongShortCode(card.songId, card.shortCode)) &&
    text(card.title) && (card.creator === undefined || str(card.creator)) && (card.timelineTitle === undefined || text(card.timelineTitle)) &&
    str(card.lyrics) && typeof card.hasCover === 'boolean' &&
    typeof card.expiresAt === 'string' && Number.isFinite(Date.parse(card.expiresAt))
 }
 if(/\/shares$/.test(path))return obj(value)&&text(value.id)&&text(value.token)&&text(value.expiresAt)
 if(/\/download$/.test(path))return obj(value)&&typeof value.unlocked==='boolean'&&num(value.price)
 if(/^public\/gifts\//.test(path))return obj(value)&&str(value.title)&&str(value.lyrics)
 return Array.isArray(value)||obj(value)&&Object.keys(value).length>0
}
