export const domesticPlatforms = ['qq', 'kugou', 'kuwo', 'netease', 'huawei', 'qishui']
export const overseasPlatforms = ['spotify', 'apple', 'youtube']

// Platform artwork is bundled locally from the publishers' App Store listings and Huawei's official site.
// Original artwork URLs and publishers are recorded with the image assets.
export const platformInfo: Record<string, { name: string; english: string; logo?: string; glyph?: string; background?: string; color?: string }> = {
  qq: { name: 'QQ音乐', english: 'QQ Music', logo: '/brand/platforms/qq.jpg' },
  kugou: { name: '酷狗音乐', english: 'Kugou Music', logo: '/brand/platforms/kugou.jpg' },
  kuwo: { name: '酷我音乐', english: 'Kuwo Music', logo: '/brand/platforms/kuwo.jpg' },
  netease: { name: '网易云音乐', english: 'NetEase Cloud Music', logo: '/brand/platforms/netease.jpg' },
  huawei: { name: '华为音乐', english: 'Huawei Music', logo: '/brand/platforms/huawei.png' },
  qishui: { name: '汽水音乐', english: 'Qishui Music', logo: '/brand/platforms/qishui.jpg' },
  spotify: { name: 'Spotify', english: 'Spotify', logo: '/brand/platforms/spotify.jpg' },
  apple: { name: 'Apple Music', english: 'Apple Music', logo: '/brand/platforms/apple.jpg' },
  youtube: { name: 'YouTube Music', english: 'YouTube Music', logo: '/brand/platforms/youtube.jpg' },
  amazon: { name: 'Amazon Music', english: 'Amazon Music', glyph: 'am', background: '#eff3fa', color: '#2157d8' },
  tiktok: { name: 'TikTok', english: 'TikTok', glyph: '♪', background: '#201c20', color: '#fff' },
}
