import { afterEach, expect, it, vi } from 'vitest'
import { requestJson, resetCreatorSession } from '../src/shared/http/api-client'
import { renameAudioTitle } from '../src/modules/works/api/detail'

const work={id:'work-a',version:2,recipient:'',occasion:'',story:'故事',message:'',style:'民谣',title:'新歌名',vocalGender:'AUTO'}
const asset={id:'audio-a',workId:work.id,origin:'GENERATED',contentType:'audio/mpeg',byteSize:100,finalizedTitle:null as string|null}
const path=`app/works/${work.id}/audio/${asset.id}/title`
afterEach(()=>{vi.unstubAllGlobals();resetCreatorSession()})
const reply=(body:unknown,status=200)=>new Response(JSON.stringify(body),{status})

it.each([null,'新歌名'])('accepts the actual rename response before/after finalization: %s',async finalizedTitle=>{
 const result={asset:{...asset,finalizedTitle},work,titleReview:null}
 vi.stubGlobal('fetch',vi.fn(async()=>reply(result)))
 await expect(requestJson(path,'PUT',{})).resolves.toEqual(result)
})

it('binds both returned objects to the requested work and recording',async()=>{
 for(const result of [{},{asset,work:{}},{asset:{...asset,id:'another'},work},
   {asset:{...asset,workId:'another'},work},{asset,work:{...work,id:'another'}},
   {asset,work,titleReview:{kind:'SONG_TITLE',status:'UNKNOWN'}}]) {
  vi.stubGlobal('fetch',vi.fn(async()=>reply(result)))
  await expect(requestJson(path,'PUT',{})).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 }
})

it('accepts pending title moderation without falsely declaring the new name applied',async()=>{
 const result={asset:{...asset,finalizedTitle:'原歌名'},work,titleReview:{kind:'SONG_TITLE',status:'PENDING',id:'review',message:'新内容正在审核，原内容继续显示。'}}
 vi.stubGlobal('fetch',vi.fn(async()=>reply(result)))
 await expect(requestJson(path,'PUT',{})).resolves.toEqual(result)
})

it('reads back an uncertain successful write and never sends a second rename',async()=>{
 const send=vi.fn(async(url:RequestInfo|URL,options?:RequestInit)=>{
  const p=String(url)
  if(p.endsWith('/csrf'))return reply({token:'token'})
  if(p.endsWith('/session'))return reply({creatorId:'creator'})
  if(options?.method==='PUT')return reply({})
  if(p.endsWith('/audio'))return reply([asset])
  if(p.includes('/text-reviews'))return reply([])
  return reply(work)
 })
 vi.stubGlobal('fetch',send)
 await expect(renameAudioTitle(work.id,asset.id,1,null,'新歌名')).resolves.toMatchObject({asset,work})
 expect(send.mock.calls.filter(([,init])=>init?.method==='PUT')).toHaveLength(1)
})

it('preserves the uncertain outcome when the read shows a different name',async()=>{
 const send=vi.fn(async(url:RequestInfo|URL,options?:RequestInit)=>{
  const p=String(url)
  if(p.endsWith('/csrf'))return reply({token:'token'})
  if(p.endsWith('/session'))return reply({creatorId:'creator'})
  if(options?.method==='PUT')return reply({})
  if(p.endsWith('/audio'))return reply([asset])
  return reply({...work,title:'其他歌名'})
 })
 vi.stubGlobal('fetch',send)
 await expect(renameAudioTitle(work.id,asset.id,1,null,'新歌名')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 expect(send.mock.calls.filter(([,init])=>init?.method==='PUT')).toHaveLength(1)
})
