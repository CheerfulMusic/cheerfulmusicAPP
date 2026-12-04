// @vitest-environment happy-dom
import { mount, flushPromises } from '@vue/test-utils'
import { nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import YoutubeUpload from '../src/modules/works/components/YoutubeUpload.vue'

const api = vi.hoisted(() => ({ owner: 'owner-a', upload: vi.fn(), status: vi.fn(), connect: vi.fn(), disconnect: vi.fn() }))
vi.mock('../src/modules/works/api/youtube', () => ({
  uploadYoutubeVideo: api.upload, youtubeUploadStatus: api.status,
  connectYoutube: api.connect, disconnectYoutube: api.disconnect,
}))
vi.mock('../src/shared/http/api-client', () => ({ currentCreatorId: () => api.owner }))
vi.mock('../src/shared/i18n', () => ({ t: (key: string) => key }))
const channel = 'UCabcdefghijklmnopqrstuv'
const props = { work: 'work-a', asset: 'asset-a', songTitle: 'Song', link: 'https://cheerfulmusic.com/s/song',
  account: { enabled: true, channelId: channel, channelTitle: 'My channel' } }
let wrapper: ReturnType<typeof mount>
let navigate: ReturnType<typeof vi.spyOn>
beforeEach(() => {
  vi.resetAllMocks()
  vi.useFakeTimers()
  localStorage.clear()
  sessionStorage.clear()
  api.owner = 'owner-a'
  api.status.mockResolvedValue({ state: 'NEW', videoId: null })
  api.upload.mockResolvedValue({ state: 'READY', videoId: 'abcdefghijk' })
  navigate = vi.spyOn(window.location, 'assign').mockImplementation(() => {})
})
afterEach(() => {
  wrapper?.unmount()
  vi.restoreAllMocks()
  vi.useRealTimers()
})
async function settle() { await flushPromises(); await nextTick() }
async function confirm() {
  await wrapper.get('select[required]').setValue('no')
  await wrapper.get('form').trigger('submit')
  await settle()
}
it('queues the confirmed metadata while rendering and uploads exactly once when ready', async () => {
  wrapper = mount(YoutubeUpload, { props })
  await wrapper.get('input').setValue('My song')
  await confirm()
  expect(wrapper.text()).toContain('视频准备就绪后将自动上传')
  expect(api.upload).not.toHaveBeenCalled()
  expect(wrapper.get('input').attributes('disabled')).toBeDefined()
  await wrapper.get('form').trigger('submit')
  await wrapper.setProps({ video: 'rendered-video' })
  await settle()
  expect(api.status).toHaveBeenCalledExactlyOnceWith('work-a', 'asset-a', 'rendered-video', channel)
  expect(api.upload).toHaveBeenCalledExactlyOnceWith('work-a', 'asset-a', 'rendered-video', {
    title: 'My song', description: '完整歌曲试听\n' + props.link,
    privacy: 'private', madeForKids: false, channelId: channel,
  })
  expect(navigate).toHaveBeenCalledExactlyOnceWith('https://studio.youtube.com/video/abcdefghijk/edit')
  expect(wrapper.find('input[type="file"]').exists()).toBe(false)
})
it('renders a ready video without uploading before explicit confirmation', async () => {
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready' } })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  await confirm()
  expect(api.upload).toHaveBeenCalledTimes(1)
  expect(navigate).toHaveBeenCalledTimes(1)
})
it('cancels a queued upload while allowing video generation to complete', async () => {
  wrapper = mount(YoutubeUpload, { props })
  await confirm()
  await wrapper.findAll('button').find(b => b.text() === '取消自动上传')!.trigger('click')
  await wrapper.setProps({ video: 'ready' })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  expect(navigate).not.toHaveBeenCalled()
})
it('clears confirmation after rendering fails and requires a fresh confirmation after retry', async () => {
  wrapper = mount(YoutubeUpload, { props })
  await confirm()
  await wrapper.setProps({ renderFailed: true })
  expect(wrapper.text()).toContain('请先重试生成视频')
  await wrapper.setProps({ renderFailed: false, video: 'ready' })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  await confirm()
  expect(api.upload).toHaveBeenCalledTimes(1)
})
it('keeps a late previous-song response from uploading or navigating', async () => {
  let reply!: (value: { state: string; videoId: string }) => void
  api.upload.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready' } })
  await settle()
  await confirm()
  await wrapper.setProps({ asset: 'asset-b', video: undefined })
  reply({ state: 'READY', videoId: 'abcdefghijk' })
  await settle()
  expect(navigate).not.toHaveBeenCalled()
  await wrapper.setProps({ video: 'other-video' })
  await settle()
  expect(api.upload).toHaveBeenCalledTimes(1)
})
it('checks an existing upload and opens its Studio page without uploading again', async () => {
  api.status.mockResolvedValueOnce({ state: 'PENDING', videoId: null })
    .mockResolvedValueOnce({ state: 'READY', videoId: 'abcdefghijk' })
  wrapper = mount(YoutubeUpload, { props })
  await confirm()
  await wrapper.setProps({ video: 'ready' })
  await settle()
  await vi.advanceTimersByTimeAsync(2000)
  expect(api.upload).not.toHaveBeenCalled()
  expect(navigate).toHaveBeenCalledExactlyOnceWith('https://studio.youtube.com/video/abcdefghijk/edit')
})
it('queries a timed-out upload until its existing video is confirmed without posting again', async () => {
  api.upload.mockRejectedValueOnce(new Error('timeout'))
  api.status.mockResolvedValueOnce({ state: 'NEW', videoId: null })
    .mockResolvedValueOnce({ state: 'PENDING', videoId: null })
    .mockResolvedValueOnce({ state: 'READY', videoId: 'abcdefghijk' })
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready' } })
  await settle()
  await confirm()
  await vi.advanceTimersByTimeAsync(2000)
  expect(api.upload).toHaveBeenCalledTimes(1)
  expect(navigate).toHaveBeenCalledTimes(1)
})
it('allows cancellation if the pre-upload status check fails', async () => {
  api.status.mockRejectedValueOnce(new Error('offline'))
  wrapper = mount(YoutubeUpload, { props })
  await confirm()
  await wrapper.setProps({ video: 'ready' })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  await wrapper.findAll('button').find(b => b.text() === '取消自动上传')!.trigger('click')
  expect(wrapper.get('button[type="submit"]').attributes('disabled')).toBeUndefined()
})
it('does not upload if the channel changes while the video is being prepared', async () => {
  wrapper = mount(YoutubeUpload, { props })
  await confirm()
  await wrapper.setProps({ account: { ...props.account, channelId: 'UCdifferentchannelxxxxxx' } })
  await wrapper.setProps({ video: 'ready' })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
})

it('keeps Google authorization valid when video rendering finishes at the same time', async () => {
  let reply!: (url: string) => void
  api.connect.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
  wrapper = mount(YoutubeUpload, { props: { ...props, account: { enabled: true, channelId: null, channelTitle: null } } })
  await wrapper.get('button').trigger('click')
  await wrapper.setProps({ video: 'ready' })
  reply('https://accounts.google.com/o/oauth2/v2/auth?test')
  await settle()
  expect(navigate).toHaveBeenCalledExactlyOnceWith('https://accounts.google.com/o/oauth2/v2/auth?test')
})
it('discards Google authorization when its song panel has been closed', async () => {
  let reply!: (url: string) => void
  api.connect.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
  wrapper = mount(YoutubeUpload, { props: { ...props, account: { enabled: true, channelId: null, channelTitle: null } } })
  await wrapper.get('button').trigger('click')
  wrapper.unmount()
  reply('https://accounts.google.com/o/oauth2/v2/auth?test')
  await settle()
  expect(navigate).not.toHaveBeenCalled()
})

it('starts Google authorization directly from the desktop YouTube click', async () => {
  api.connect.mockResolvedValue('https://accounts.google.com/o/oauth2/v2/auth?test')
  wrapper = mount(YoutubeUpload, { props: { ...props, desktopRequest: 1,
    account: { enabled: true, channelId: null, channelTitle: null } } })
  await settle()
  expect(api.connect).toHaveBeenCalledExactlyOnceWith('work-a', 'asset-a')
  expect(navigate).toHaveBeenCalledExactlyOnceWith('https://accounts.google.com/o/oauth2/v2/auth?test')
  expect(api.upload).not.toHaveBeenCalled()
})
it('fills artist and song link, uploads privately and opens Studio with one desktop request', async () => {
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, artist: 'Artist', video: 'ready', desktopRequest: 1 } })
  await settle()
  expect(api.upload).toHaveBeenCalledExactlyOnceWith('work-a', 'asset-a', 'ready', {
    title: 'Song', description: 'Artist\n完整歌曲试听\n' + props.link,
    privacy: 'private', madeForKids: false, channelId: channel,
  })
  expect(navigate).toHaveBeenCalledExactlyOnceWith('https://studio.youtube.com/video/abcdefghijk/edit')
})
it('asks for the first audience choice before automatically uploading a private video', async () => {
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 1 } })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  expect(wrapper.text()).toContain('请先选择儿童受众设置')
  await wrapper.get('select[required]').setValue('yes')
  await settle()
  expect(api.upload).toHaveBeenCalledTimes(1)
  expect(api.upload.mock.calls[0][3]).toMatchObject({ privacy: 'private', madeForKids: true })
})
it('does not treat a connected query parameter as upload permission', async () => {
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 0, resume: 'connected' } })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  expect(navigate).not.toHaveBeenCalled()
})
it('continues once after OAuth only with the matching tab-local intent', async () => {
  const { rememberYoutubeDesktopIntent } = await import('../src/modules/works/model/youtube-desktop-intent')
  rememberYoutubeDesktopIntent({ owner: api.owner, work: props.work, asset: props.asset,
    title: props.songTitle, artist: '', link: props.link })
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 0, resume: 'connected' } })
  await settle()
  expect(api.upload).toHaveBeenCalledTimes(1)
  expect(sessionStorage.getItem('qingfeng.youtube.desktop-intent.v1')).toBeNull()
})
it('opens an already uploaded desktop video without creating another upload', async () => {
  api.status.mockResolvedValue({ state: 'READY', videoId: 'abcdefghijk' })
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 1 } })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  expect(navigate).toHaveBeenCalledExactlyOnceWith('https://studio.youtube.com/video/abcdefghijk/edit')
})
it('does not navigate or submit under a silently changed identity', async () => {
  let reply!: (value: { state: string; videoId: string }) => void
  api.upload.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 1 } })
  await settle()
  api.owner = 'owner-b'
  reply({ state: 'READY', videoId: 'abcdefghijk' })
  await settle()
  expect(navigate).not.toHaveBeenCalled()
})

it('never auto-posts when the ready-video status check failed', async () => {
  api.status.mockRejectedValueOnce(new Error('offline'))
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 1 } })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  expect(navigate).not.toHaveBeenCalled()
})
it('waits for an existing desktop upload and never posts it again', async () => {
  api.status.mockResolvedValueOnce({ state: 'PENDING', videoId: null })
    .mockResolvedValueOnce({ state: 'PENDING', videoId: null })
    .mockResolvedValueOnce({ state: 'READY', videoId: 'abcdefghijk' })
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 1 } })
  await settle()
  await vi.advanceTimersByTimeAsync(2000)
  expect(api.upload).not.toHaveBeenCalled()
  expect(navigate).toHaveBeenCalledExactlyOnceWith('https://studio.youtube.com/video/abcdefghijk/edit')
})
it('does not resume automatically after Google consent was cancelled', async () => {
  const { rememberYoutubeDesktopIntent } = await import('../src/modules/works/model/youtube-desktop-intent')
  rememberYoutubeDesktopIntent({ owner: api.owner, work: props.work, asset: props.asset,
    title: props.songTitle, artist: '', link: props.link })
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 0, resume: 'cancelled' } })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  expect(sessionStorage.getItem('qingfeng.youtube.desktop-intent.v1')).toBeNull()
})

it('clears desktop continuation if the panel closes before authorization returns', async () => {
  let reply!: (url: string) => void
  api.connect.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
  wrapper = mount(YoutubeUpload, { props: { ...props, desktopRequest: 1,
    account: { enabled: true, channelId: null, channelTitle: null } } })
  expect(sessionStorage.getItem('qingfeng.youtube.desktop-intent.v1')).not.toBeNull()
  wrapper.unmount()
  expect(sessionStorage.getItem('qingfeng.youtube.desktop-intent.v1')).toBeNull()
  reply('https://accounts.google.com/o/oauth2/v2/auth?test')
  await settle()
  expect(navigate).not.toHaveBeenCalled()
})
it('does not retry a desktop upload whose result is unknown', async () => {
  api.status.mockResolvedValue({ state: 'UNKNOWN', videoId: null })
  localStorage.setItem('qingfeng.youtube.audience.' + channel, 'no')
  wrapper = mount(YoutubeUpload, { props: { ...props, video: 'ready', desktopRequest: 1 } })
  await settle()
  expect(api.upload).not.toHaveBeenCalled()
  expect(navigate).not.toHaveBeenCalled()
  expect(wrapper.text()).toContain('上传结果待确认')
})
