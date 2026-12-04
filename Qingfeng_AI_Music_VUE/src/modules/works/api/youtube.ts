import { getJson, requestJson } from '../../../shared/http/api-client'

export interface YoutubeAccount {
  enabled: boolean
  channelId: string | null
  channelTitle: string | null
}

export interface YoutubeUpload {
  state: 'NEW' | 'PENDING' | 'READY' | 'UNKNOWN' | 'FAILED' | 'RECONNECT'
  videoId: string | null
}

export type YoutubePrivacy = 'private' | 'unlisted' | 'public'

export const youtubeAccount = async () => getJson<YoutubeAccount>('app/youtube/account')
export const disconnectYoutube = () => requestJson<{ disconnected: boolean }>('app/youtube/disconnect', 'POST', {})

export async function connectYoutube(work: string, asset: string) {
  const response = await requestJson<{ url: string }>('app/youtube/authorize', 'POST', { work, asset })
  const url = new URL(response.url)
  if (url.origin !== 'https://accounts.google.com' || url.pathname !== '/o/oauth2/v2/auth')
    throw new Error('YouTube authorization URL is invalid.')
  return url.href
}

function videoEndpoint(work: string, asset: string, video: string) {
  return ['app', 'works', work, 'shares', asset, 'video', video, 'youtube'].map(encodeURIComponent).join('/')
}

export const youtubeUploadStatus = (work: string, asset: string, video: string, channel: string) =>
  getJson<YoutubeUpload>(videoEndpoint(work, asset, video) + '?channel=' + encodeURIComponent(channel))

export const uploadYoutubeVideo = (work: string, asset: string, video: string, metadata: {
  title: string; description: string; privacy: YoutubePrivacy; madeForKids: boolean; channelId: string
}) => requestJson<YoutubeUpload>(videoEndpoint(work, asset, video), 'POST', metadata, 45_000)
