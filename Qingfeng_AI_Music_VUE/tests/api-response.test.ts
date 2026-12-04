import {afterEach,describe,it,expect,vi} from 'vitest'
import {requestJson,uploadForm,resetCreatorSession} from '../src/shared/http/api-client'
afterEach(()=>{vi.unstubAllGlobals();resetCreatorSession()})
const reply=(value:unknown,status=200)=>new Response(JSON.stringify(value),{status})
describe('网关切换后的请求恢复', () => {
 it.each([502, 504])('作品列表在 %s 后使用同一截止时间重读一次', async status => {
  const send = vi.fn<typeof fetch>().mockResolvedValueOnce(reply({}, status)).mockResolvedValueOnce(reply([]))
  vi.stubGlobal('fetch', send)
  await expect(requestJson('app/works?page=0')).resolves.toEqual([])
  expect(send).toHaveBeenCalledTimes(2)
  expect(send.mock.calls[0]?.[1]?.signal).toBe(send.mock.calls[1]?.[1]?.signal)
 })
 it('第二次网关错误原样返回', async () => {
  const send = vi.fn(async () => reply({}, 502))
  vi.stubGlobal('fetch', send)
  await expect(requestJson('app/works')).rejects.toMatchObject({ status: 502 })
  expect(send).toHaveBeenCalledTimes(2)
 })
 it.each([['POST', 'app/works/w/generations', 502], ['PUT', 'app/works/w', 504],
          ['GET', 'app/works', 503], ['GET', 'app/paypal/orders', 502]] as const)(
  '%s %s 在 %s 时保留原结果供业务核对', async (method, path, status) => {
   const send = vi.fn(async () => reply({}, status))
   vi.stubGlobal('fetch', send)
   await expect(requestJson(path, method)).rejects.toMatchObject({ status })
   expect(send).toHaveBeenCalledTimes(1)
  })
 it('到达原截止时间或收到 Retry-After 时不发出第二次读取', async () => {
  const slow = vi.fn(async () => reply({}, 502))
  vi.stubGlobal('fetch', slow)
  await expect(requestJson('app/works', 'GET', undefined, 10)).rejects.toMatchObject({ status: 408 })
  expect(slow).toHaveBeenCalledTimes(1)
  const advised = vi.fn(async () => new Response('{}', { status: 504, headers: { 'Retry-After': '3' } }))
  vi.stubGlobal('fetch', advised)
  await expect(requestJson('app/works')).rejects.toMatchObject({ status: 504, retryAfter: 3 })
  expect(advised).toHaveBeenCalledTimes(1)
 })
})
describe('R1 响应读取与业务结果校验',()=>{
 it.each(['public/discover/songs/song/2/lyrics','public/artists/artist/songs/song/2/profile-lyrics'])(
  '%s 接受播放歌词并拒绝编辑历史',async path=>{
   const body={status:'READY',text:'原词',lines:[{text:'原词',start:40,end:45}],canSync:false}
   vi.stubGlobal('fetch',vi.fn(async()=>reply(body)))
   await expect(requestJson(path)).resolves.toEqual(body)
   vi.stubGlobal('fetch',vi.fn(async()=>reply([])))
   await expect(requestJson(path)).rejects.toThrow()
 })
 it('公开歌曲接受可选封面标识，并校验新字段类型', async () => {
  const profile = { stageName: '歌手', tagline: '', avatarKey: null, coverKey: null, featuredReleaseId: null }
  const song = { id: 'song', version: 1, title: '歌名', hasCover: true }
  for (const coverVersion of [undefined, null, 'cover']) {
   const body = { ...profile, songs: [{ ...song, ...(coverVersion === undefined ? {} : { coverVersion }) }] }
   vi.stubGlobal('fetch', vi.fn(async () => reply(body)))
   await expect(requestJson('public/artists/artist')).resolves.toEqual(body)
  }
  vi.stubGlobal('fetch', vi.fn(async () => reply({ ...profile, songs: [{ ...song, coverVersion: {} }] })))
  await expect(requestJson('public/artists/artist')).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
 })
 it('封面读取和保存接受自动生成图片，并继续拒绝未知来源', async () => {
  const path = 'app/works/work/covers'
  for (const origin of ['UPLOADED', 'AI', 'AUTO']) {
   const state = { currentCoverId: 'cover', version: 1, assets: [{ id: 'cover', origin }], edits: [], aiAvailable: false }
   vi.stubGlobal('fetch', vi.fn(async () => reply(state)))
   await expect(requestJson(path)).resolves.toEqual(state)
   await expect(requestJson(`${path}/selection`, 'PUT', { coverId: 'cover', expectedVersion: 0 })).resolves.toEqual(state)
  }
  vi.stubGlobal('fetch', vi.fn(async () => reply({ currentCoverId: 'cover', version: 1, assets: [{ id: 'cover', origin: 'UNKNOWN' }], edits: [], aiAvailable: false })))
  await expect(requestJson(path)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
 })
 it('删除作品必须收到明确确认，空响应不能伪装成删除成功',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>reply({deleted:true})))
  await expect(requestJson('app/works/work?acknowledgeCompleted=true','DELETE')).resolves.toEqual({deleted:true})
  vi.stubGlobal('fetch',vi.fn(async()=>reply({})))
  await expect(requestJson('app/works/work?acknowledgeCompleted=true','DELETE')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 })
 it.each(['CANCELLED','FAILED','UNKNOWN'])('订单列表和详情接受合法状态 %s，并保留服务端原始含义',async status=>{
  const order={orderId:'order',status,credits:300,createdAt:'2026-11-09T05:00:00Z'}
  for(const provider of ['payments','paypal']){
   vi.stubGlobal('fetch',vi.fn(async()=>reply({orders:[order]})))
   await expect(requestJson(`app/${provider}/orders`)).resolves.toEqual({orders:[order]})
   vi.stubGlobal('fetch',vi.fn(async()=>reply(order)))
   await expect(requestJson(`app/${provider}/orders/order`)).resolves.toEqual(order)
  }
 })
 it('取消响应必须提供完整订单状态，不能把空对象或任意状态当作成功',async()=>{
  for(const value of [{},{orderId:'order',status:'CANCELLED'},{orderId:'order',status:'INVALID',credits:300}]){
   vi.stubGlobal('fetch',vi.fn(async()=>reply(value)))
   await expect(requestJson('app/paypal/orders/order/close','POST')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  }
  vi.stubGlobal('fetch',vi.fn(async()=>reply({orderId:'order',status:'CANCELLED',credits:300})))
  await expect(requestJson('app/paypal/orders/order/close','POST')).resolves.toMatchObject({status:'CANCELLED'})
 })
 it('PayPal SDK 配置必须注明环境，启用时必须有公开 client ID',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>reply({enabled:true,clientId:'',environment:'sandbox'})))
  await expect(requestJson('app/paypal/sdk-config')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  vi.stubGlobal('fetch',vi.fn(async()=>reply({enabled:false,clientId:'',environment:'sandbox'})))
  await expect(requestJson('app/paypal/sdk-config')).resolves.toMatchObject({enabled:false})
 })
 it('购买与积分响应缺少关键字段时不能视为成功',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>reply({enabled:true,packages:[{id:'a',title:'Starter',currency:'GBP',credits:100}]})))
  await expect(requestJson('app/payments/catalog')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  vi.stubGlobal('fetch',vi.fn(async()=>reply({orderId:'order'})))
  await expect(requestJson('app/payments/orders','POST',{packageId:'a'})).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  vi.stubGlobal('fetch',vi.fn(async()=>reply({enabled:true,balance:10})))
  await expect(requestJson('app/credits')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 })
 it('账户订单列表需要明确状态和归属订单信息',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>reply({orders:[{orderId:'order',status:'PENDING',credits:100}]})))
  await expect(requestJson('app/payments/orders')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  vi.stubGlobal('fetch',vi.fn(async()=>reply({orders:[{orderId:'order',status:'PENDING',credits:100,createdAt:'2026-11-05T00:00:00Z'}]})))
  await expect(requestJson('app/payments/orders')).resolves.toMatchObject({orders:[{status:'PENDING'}]})
 })
 it('200响应体读取超时仍抛408，写入结果不能伪装成功',async()=>{
  vi.stubGlobal('fetch',vi.fn(async(_url,init:RequestInit)=>({ok:true,status:200,text:()=>new Promise((_resolve,reject)=>init.signal!.addEventListener('abort',()=>reject(new DOMException('aborted','AbortError'))))})))
  await expect(requestJson('audit/body','POST',{},15)).rejects.toMatchObject({status:408})
 })
 it.each(['{broken','<html>proxy error</html>','', '{}','null'])('拒绝损坏或不完整的成功工作对象：%s',async raw=>{
  vi.stubGlobal('fetch',vi.fn(async()=>new Response(raw,{status:200})))
  await expect(requestJson('app/works/work','PUT',{})).rejects.toMatchObject({status:0,code:'INVALID_RESPONSE'})
 })
 it('缺少业务必需字段的语法有效JSON也不能清除草稿',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>reply({id:'w'})))
  await expect(requestJson('app/works','POST',{})).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  await expect(requestJson('app/works/w/generations','POST',{})).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 })
 it('200响应体连接中断被标记为未知，不能返回成功',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>({ok:true,status:200,text:async()=>{throw new TypeError('body interrupted')}})))
  await expect(requestJson('app/works','POST',{})).rejects.toMatchObject({status:0})
 })
 it('音乐设置必须有完整偏好，选项目录必须有显示和生成所需字段',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>reply({preferences:{},catalogVersion:1,style:'folk',negativeTags:'',summaryZh:'民谣',summaryEn:'Folk'})))
  await expect(requestJson('app/music-settings/preview','POST',{})).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  vi.stubGlobal('fetch',vi.fn(async()=>reply({version:1,groups:[{id:'genre',options:[{id:'folk'}]}],recipes:[]})))
  await expect(requestJson('app/music-settings/catalog')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 })
 it('单句押韵接口读取候选与可空韵脚，不把结果当成歌词版本',async()=>{
  const path='app/works/w/lyrics/rhyme-line'
  const ends={referenceIndex:1,original:{word:'dawn',sound:'ɔːn'},reference:{word:'light',sound:'aɪt'}}
  const suggestions={...ends,status:'SUGGESTIONS',candidates:[{
   text:'I stayed awake all night',ending:{word:'night',sound:'aɪt'},match:'EXACT',syllables:6,
  }]}
  for(const value of [
   suggestions,
   {status:'CHOOSE_REFERENCE',referenceIndex:null,original:ends.original,reference:null,candidates:[]},
   {...ends,status:'UNKNOWN_PRONUNCIATION',reference:null,candidates:[]},
   {...ends,status:'NO_MATCH',candidates:[]},
  ]){
   vi.stubGlobal('fetch',vi.fn(async()=>reply(value)))
   await expect(requestJson(path,'POST',{})).resolves.toEqual(value)
  }
  for(const value of [
   {...suggestions,candidates:[]},
   {...suggestions,referenceIndex:-1},
   {...suggestions,candidates:[{text:'I stayed awake all night',ending:null,match:'EXACT'}]},
  ]){
   vi.stubGlobal('fetch',vi.fn(async()=>reply(value)))
   await expect(requestJson(path,'POST',{})).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  }
 })
 it('上传体读取超时也保留未知语义',async()=>{
  vi.stubGlobal('fetch',vi.fn(async(url:string)=>url.endsWith('/csrf')?reply({token:'token'}):url.endsWith('/session')?reply({creatorId:'creator'}):{ok:true,status:200,text:async()=>{throw new DOMException('timed out','TimeoutError')}}))
  await expect(uploadForm('app/works/w/audio',new FormData())).rejects.toMatchObject({status:408})
 })
 it('只有明确的空响应接口允许204/空200，其他204仍视为未知',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>new Response(null,{status:204})))
  await expect(requestJson('app/works/w/shares','DELETE')).resolves.toBeUndefined()
  await expect(requestJson('app/works/w/generations/t/retry-archive','POST',{})).resolves.toBeUndefined()
  await expect(requestJson('app/works/w','PUT',{})).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 })
 it('错误页保留HTTP失败语义，不会返回空对象',async()=>{
  vi.stubGlobal('fetch',vi.fn(async()=>new Response('<html>Bad Gateway</html>',{status:502})))
  await expect(requestJson('app/works','POST',{})).rejects.toMatchObject({status:502})
 })
 it('上传响应也校验必需字段且不自动重试',async()=>{
  const fetch=vi.fn(async(url:string)=>url.endsWith('/csrf')?reply({token:'token'}):url.endsWith('/session')?reply({creatorId:'creator'}):reply({}))
  vi.stubGlobal('fetch',fetch);await expect(uploadForm('app/works/w/audio',new FormData())).rejects.toMatchObject({code:'INVALID_RESPONSE'})
  expect(fetch).toHaveBeenCalledTimes(3)
 })
})

it('版本备注保存和删除必须收到匹配的版本确认',async()=>{
 const asset={id:'audio',workId:'work',origin:'GENERATED',byteSize:4,contentType:'audio/mpeg',note:'婚礼',noteVersion:1,versionNumber:2}
 vi.stubGlobal('fetch',vi.fn(async()=>reply(asset)))
 await expect(requestJson('app/works/work/audio/audio/note','PUT',{})).resolves.toEqual(asset)
 for(const bad of [{...asset,id:'other'},{...asset,note:500},{...asset,noteVersion:-1}]){
  vi.stubGlobal('fetch',vi.fn(async()=>reply(bad)));await expect(requestJson('app/works/work/audio/audio/note','PUT',{})).rejects.toMatchObject({code:'INVALID_RESPONSE'})
 }
 vi.stubGlobal('fetch',vi.fn(async()=>reply({deleted:true,assetId:'audio'})))
 await expect(requestJson('app/works/work/audio/audio','DELETE')).resolves.toEqual({deleted:true,assetId:'audio'})
 vi.stubGlobal('fetch',vi.fn(async()=>reply({deleted:true,assetId:'other'})))
 await expect(requestJson('app/works/work/audio/audio','DELETE')).rejects.toMatchObject({code:'INVALID_RESPONSE'})
})
