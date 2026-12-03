import headerLockup from '../../../public/brand/header-lockup.svg?raw'

export interface CreatorCertificate {
  id: string
  number: string
  creatorName: string
  songTitle: string
  workId: string
  issuedAt: string
  acknowledged: boolean
}

export const certificateWidth = 900
export const certificateHeight = 1580

const entities: Record<string, string> = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&apos;' }
const escapeXml = (value: string) => value.replace(/[&<>"']/g, character => entities[character])
const month = new Intl.DateTimeFormat('en-US', { month: 'long', year: 'numeric', timeZone: 'America/New_York' })

// Fit long names and multilingual song titles in the same space on screen and in the saved image.
function personalText(value: string, center: number, preferredSize: number) {
  const characters = Array.from(value.trim())
  const columns = (character: string) => /[MW@]|[^\x20-\x7e]/u.test(character) ? 1 : 0.65
  let size = preferredSize
  let lines: string[] = []
  for (; size >= 18; size -= 2) {
    const capacity = Math.floor(770 / size)
    lines = []
    let line = ''
    let width = 0
    for (const character of characters) {
      if (width + columns(character) > capacity) {
        const boundary = line.lastIndexOf(' ')
        const split = boundary > 0 ? boundary : line.length
        lines.push(line.slice(0, split))
        line = line.slice(split).trimStart()
        width = Array.from(line).reduce((sum, c) => sum + columns(c), 0)
      }
      line += character
      width += columns(character)
    }
    if (line.trim()) lines.push(line.trim())
    if (lines.length * size * 1.14 <= 122) break
  }
  const spacing = size * 1.14
  const start = center - (lines.length - 1) * spacing / 2
  return lines.map((line, index) => `<text x="450" y="${start + index * spacing}" font-size="${size}" font-weight="700">${escapeXml(line)}</text>`).join('')
}

const waveform = Array.from({ length: 75 }, (_, index) => {
  const height = 12 + 95 * Math.abs(Math.sin(index * 0.42) * Math.cos(index * 0.14)) ** 1.6
  return `<path d="M${80 + index * 10} ${1040 - height / 2}v${height}"/>`
}).join('')

export type CertificateArtwork = Pick<CreatorCertificate, 'creatorName' | 'issuedAt'> & { number?: string; songTitle?: string }

export function certificateSvg(certificate: CertificateArtwork) {
  return `<svg xmlns="http://www.w3.org/2000/svg" width="${certificateWidth}" height="${certificateHeight}" viewBox="0 0 900 1580">
    <rect width="900" height="1580" rx="30" fill="#fff"/>
    <rect x="3" y="3" width="894" height="1574" rx="30" fill="none" stroke="#e6e5e3" stroke-width="3"/>
    <g font-family="Arial, Microsoft YaHei, sans-serif" text-anchor="middle" fill="#141414">
      <text x="450" y="90" font-size="41" font-weight="600" fill="#e64932">CHEERFUL MUSIC</text>
      <text x="450" y="159" font-size="30" fill="#606060">NEW YORK AI SUMMIT 2026</text>
      <path d="M48 216H852 M48 1280H852" fill="none" stroke="#e9e9e7" stroke-width="2"/>
      <svg x="297" y="266" width="306" height="72">${headerLockup}</svg>
      <text x="450" y="431" font-size="63" font-weight="700">MUSIC CREATOR</text>
      <text x="450" y="508" font-size="63" font-weight="700">CERTIFICATE</text>
      <text x="450" y="578" font-size="30" fill="#5f5f5f">音乐创作者纪念证书</text>
      <text x="450" y="660" font-size="34" fill="#747474">Presented to</text>
      ${personalText(certificate.creatorName, 752, 57)}
      ${certificate.songTitle ? '<text x="450" y="845" font-size="34" fill="#5f5f5f">Original Creation</text>' + personalText(certificate.songTitle, 937, 44) : ''}
      <g stroke="#e94a32" stroke-width="6" stroke-linecap="round">${waveform}</g>
      <text x="450" y="1160" font-size="37">I Created My Song in New York.</text>
      <text x="450" y="1229" font-size="30" fill="#606060">${month.format(new Date(certificate.issuedAt))} · New York</text>
      <text x="450" y="1380" font-size="40" fill="#e64932">Everyone Can Be a Creator.</text>
      <text x="450" y="1459" font-size="34" fill="#565656">cheerfulmusic.com</text>
      <text x="450" y="1528" font-size="13" letter-spacing="1" fill="#747474">${escapeXml(certificate.number ?? '')}</text>
    </g>
  </svg>`
}
