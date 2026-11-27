import type { Locale } from '../../shared/i18n/home-seo'
import { siteOrigin } from '../../shared/i18n/home-seo'

export interface EventRecording {
  id: string
  version: number
  createdAt: string
}

export interface MusicEvent {
  path: string
  title: string
  playlistTitle: string
  artwork: string
  artworkPosition: string
  date: string
  copy: Record<Locale, { name: string; date: string; guestTitle: string }>
  recordings: readonly EventRecording[]
  guestRecordings: readonly EventRecording[]
}

export const newYorkSummit: MusicEvent = {
  path: '/newyork',
  title: 'Sounds of New York',
  playlistTitle: 'Sounds of New York — AI Summit 2026',
  artwork: '/brand/events/new-york-2026/skyline.webp',
  artworkPosition: '64% 55%',
  date: '2026-12-09',
  copy: {
    en: { name: 'New York AI Summit', date: 'Dec 9, 2026', guestTitle: 'Created at the summit' },
    'zh-CN': { name: '纽约 AI 峰会', date: '2026 年 12 月 9 日', guestTitle: '纽约现场创作' },
  },
  recordings: [],
  guestRecordings: [],
}

export const eventPublicUrl = (event: MusicEvent) => siteOrigin + event.path
