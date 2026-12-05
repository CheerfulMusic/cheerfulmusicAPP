// @vitest-environment happy-dom
import { afterEach, expect, it, vi } from 'vitest'
import { editorialPublicationReporter } from '../src/shared/http/editorial-capture'
import { requestEditorialPage } from '../src/shared/http/editorial'
import { readInviteStatus } from '../src/modules/beta-access/api'

vi.mock('../src/shared/http/editorial',()=>({requestEditorialPage:vi.fn()}))
vi.mock('../src/modules/beta-access/api',()=>({readInviteStatus:vi.fn()}))
const token='11111111-1111-4111-8111-111111111111'
const replyTo='http://localhost:5174'
function channel(key:string,audience='guest') {
  const send=vi.fn()
  vi.stubGlobal('opener',{postMessage:send})
  window.history.replaceState({},'', '/?'+new URLSearchParams({verify:token,placement:key,audience,replyTo}))
  return send
}
afterEach(()=>{window.history.replaceState({},'','/');vi.unstubAllGlobals();vi.resetAllMocks()})

it.each([
  ['home','home.trending.mandopop'],['home','home.trending.electronic'],
  ['home','home.trending.global-pop'],['home','home.trending.hip-hop-rnb'],
  ['discover','discover.featured'],['discover','discover.vocal'],['discover','discover.genre.jazz-soul'],
  ['discover','discover.carousel'],['summit','summit.new-york'],
] as const)('reports the actual published %s version for %s without an invite',async(surface,key)=>{
  const send=channel(key)
  vi.mocked(requestEditorialPage).mockResolvedValue({[key]:{enabled:true,version:3,tracks:[]}})
  const report=editorialPublicationReporter(surface)
  expect(report).toBeTypeOf('function')
  await report!()
  expect(requestEditorialPage).toHaveBeenCalledWith(surface,true)
  expect(readInviteStatus).not.toHaveBeenCalled()
  expect(send).toHaveBeenCalledWith({kind:'qingfeng-editorial-verification',token,key,status:'loaded',version:3,count:0,enabled:true},replyTo)
})

it('reports fallback for a column that has never been formally published',async()=>{
  const send=channel('home.trending.mandopop')
  vi.mocked(requestEditorialPage).mockResolvedValue({})
  await editorialPublicationReporter('home')!()
  expect(send).toHaveBeenCalledWith(expect.objectContaining({status:'fallback'}),replyTo)
})

it('keeps unrelated invited columns out of the public verification flow',()=>{
  channel('discover.genre.rock')
  expect(editorialPublicationReporter('discover')).toBeUndefined()
  expect(requestEditorialPage).not.toHaveBeenCalled()
})

it('does not report a public release as an invited release after formal opening', async () => {
  const send = channel('discover.carousel', 'invited')
  vi.mocked(readInviteStatus).mockResolvedValue({ enabled: false, admitted: true, csrfToken: '', expiresAt: '' })
  await editorialPublicationReporter('discover')!()
  expect(requestEditorialPage).not.toHaveBeenCalled()
  expect(send).toHaveBeenCalledWith(expect.objectContaining({ status: 'unavailable' }), replyTo)
})
