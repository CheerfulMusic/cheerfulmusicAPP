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
  expect(send).toHaveBeenCalledWith({kind:'qingfeng-editorial-verification',token,key,status:'loaded',version:3,count:0,enabled:true,images:{checked:0,failed:0}},replyTo)
})

it('reports fallback for a column that has never been formally published',async()=>{
  const send=channel('home.trending.mandopop')
  vi.mocked(requestEditorialPage).mockResolvedValue({})
  await editorialPublicationReporter('home')!()
  expect(send).toHaveBeenCalledWith(expect.objectContaining({status:'fallback'}),replyTo)
})

it('reports failed image loading even when the public version has loaded successfully', async () => {
  const send = channel('discover.featured')
  let fail!: () => void
  vi.stubGlobal('Image', class { complete = false; naturalWidth = 0; src = ''; onload = null
    set onerror(value: (() => void) | null) { if (value) fail = value }
    removeAttribute() {}
  })
  vi.mocked(requestEditorialPage).mockResolvedValue({ 'discover.featured': { enabled: true, version: 3, tracks: [
    { ref: { source: 'SAMPLE', id: 'song', version: 0 }, title: 'Song', artist: '', audio: '/a.mp3', cover: '/broken.jpg' },
  ] } })
  const checked = editorialPublicationReporter('discover')!()
  await vi.waitFor(() => expect(fail).toBeTypeOf('function'))
  fail(); await checked
  expect(send).toHaveBeenCalledWith(expect.objectContaining({ status: 'loaded', version: 3, images: { checked: 1, failed: 1 } }), replyTo)
})

it('keeps unrelated invited columns out of the public verification flow',()=>{
  channel('discover.genre.rock')
  expect(editorialPublicationReporter('discover')).toBeUndefined()
  expect(requestEditorialPage).not.toHaveBeenCalled()
})

it('verifies the same carousel for legacy invited requests without checking an invite', async () => {
  const send = channel('discover.carousel', 'invited')
  vi.mocked(requestEditorialPage).mockResolvedValue({ 'discover.carousel': { enabled: true, version: 5, tracks: [] } })
  await editorialPublicationReporter('discover')!()
  expect(readInviteStatus).not.toHaveBeenCalled()
  expect(requestEditorialPage).toHaveBeenCalledWith('discover', true)
  expect(send).toHaveBeenCalledWith(expect.objectContaining({ status: 'loaded', version: 5 }), replyTo)
})
