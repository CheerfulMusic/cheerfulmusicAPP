import type { Locale } from '../../shared/i18n/home-seo'
import { siteOrigin } from '../../shared/i18n/home-seo'
import summitRecordings from './new-york-recordings.json'

export interface EventRecording {
  id: string
  version: number
  createdAt: string
}

export interface EventArtist {
  id: string
  description: Record<Locale, string>
}

export interface EventMediaRecording {
  id: string
  title: string
  credit: string
  createdAt: string
  audio: string
  cover: string
  durationSeconds: number
}

export interface MusicEvent {
  path: string
  editorialPlacement?: string
  title: string
  playlistTitle: string
  playlistHeading: string
  playlistCover: { artwork: string; title: readonly [string, string, string] }
  artwork: string
  artworkPosition: string
  heroArtwork: string
  heroArtworkPosition: string
  heroTitle: readonly [string, string]
  date: string
  copy: Record<Locale, { name: string; date: string; guestTitle: string }>
  recordings: readonly (EventRecording | EventMediaRecording)[]
  pinnedRecordingIds?: readonly string[]
  artists: readonly EventArtist[]
}

export const newYorkSummit: MusicEvent = {
  path: '/newyork',
  editorialPlacement: 'summit.new-york',
  title: 'Sounds of New York',
  playlistTitle: 'Sounds of New York — AI Summit 2026',
  playlistHeading: 'The Sound of New York',
  playlistCover: {
    artwork: '/brand/events/new-york-2026/playlist-sunset.webp',
    title: ['THE SOUND OF', 'NEW YORK', 'AI SUMMIT 2026'],
  },
  artwork: '/brand/events/new-york-2026/skyline.webp',
  artworkPosition: '64% 55%',
  heroArtwork: '/brand/events/new-york-2026/summit-twilight.webp',
  heroArtworkPosition: '68% 23%',
  heroTitle: ['New York', 'AI Summit 2026'],
  date: '2026-12-09',
  copy: {
    en: { name: 'New York AI Summit', date: 'Dec 9, 2026', guestTitle: 'Live Creations' },
    'zh-CN': { name: '纽约 AI 峰会', date: '2026 年 12 月 9 日', guestTitle: '现场创作作品' },
  },
  recordings: summitRecordings,
  pinnedRecordingIds: ['nyc-summit-avenue-at-4-am', 'nyc-summit-crosstown-at-three'],
  artists: [],
}

export const eventPublicUrl = (event: MusicEvent) => siteOrigin + event.path
