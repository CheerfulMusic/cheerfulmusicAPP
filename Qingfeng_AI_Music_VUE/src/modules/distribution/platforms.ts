export const domesticPlatforms = ['qq', 'kugou', 'kuwo', 'netease', 'huawei', 'qishui']
export const overseasPlatforms = ['spotify', 'apple', 'youtube', 'amazon', 'tiktok']

// Local marks keep the catalog readable without loading assets from the destinations.
export const platformInfo: Record<string, { name: string; english: string; glyph: string; background: string; color: string }> = {
  qq: { name: 'QQ音乐', english: 'QQ Music', glyph: '♪', background: '#ffda15', color: '#008a67' },
  kugou: { name: '酷狗音乐', english: 'Kugou Music', glyph: 'K', background: '#087cf0', color: '#fff' },
  kuwo: { name: '酷我音乐', english: 'Kuwo Music', glyph: 'K', background: '#ffda10', color: '#bf4804' },
  netease: { name: '网易云音乐', english: 'NetEase Cloud Music', glyph: '云', background: '#e51725', color: '#fff' },
  huawei: { name: '华为音乐', english: 'Huawei Music', glyph: '♫', background: '#fff0ed', color: '#cf181d' },
  qishui: { name: '汽水音乐', english: 'Qishui Music', glyph: '♪', background: '#1d211e', color: '#6bf046' },
  spotify: { name: 'Spotify', english: 'Spotify', glyph: '≋', background: '#1ed760', color: '#102f1d' },
  apple: { name: 'Apple Music', english: 'Apple Music', glyph: '♫', background: '#f7edf1', color: '#ce2468' },
  youtube: { name: 'YouTube Music', english: 'YouTube Music', glyph: '▶', background: '#f40009', color: '#fff' },
  amazon: { name: 'Amazon Music', english: 'Amazon Music', glyph: 'am', background: '#eff3fa', color: '#2157d8' },
  tiktok: { name: 'TikTok', english: 'TikTok', glyph: '♪', background: '#201c20', color: '#fff' },
}
