import { locale } from '../../shared/i18n'
import { copy } from './api'

const genres = [
  ['mandopop', '华语流行', 'Mandopop'],
  ['global-pop', '欧美流行', 'Western pop'],
  ['rock', '摇滚', 'Rock'],
  ['electronic', '电子', 'Electronic'],
  ['hip-hop', '嘻哈', 'Hip-hop'],
  ['rnb-soul', 'R&B / 灵魂乐', 'R&B / Soul'],
  ['folk', '民谣', 'Folk'],
  ['chinese-style', '国风', 'Chinese style'],
  ['jazz', '爵士', 'Jazz'],
  ['blues', '布鲁斯', 'Blues'],
  ['classical', '古典', 'Classical'],
  ['country', '乡村', 'Country'],
  ['metal', '金属', 'Metal'],
  ['indie', '独立', 'Indie'],
  ['instrumental', '纯音乐', 'Instrumental'],
  ['soundtrack', '影视原声', 'Soundtrack'],
  ['other', '其他', 'Other'],
] as const

export function releaseGenreOptions() {
  return genres.map(([value, zh, en]) => ({ value, label: copy(zh, en) }))
}

export function releaseGenreLabel(value: string) {
  if (value === 'pop') return copy('流行（原分类）', 'Pop (previous category)')
  const genre = genres.find(([id]) => id === value)
  return genre ? copy(genre[1], genre[2]) : value
}

export function releaseCountryLabel(value: string) {
  if (!/^[A-Z]{2}$/.test(value)) return value
  return new Intl.DisplayNames([locale.value], { type: 'region', fallback: 'none' }).of(value) ?? value
}
