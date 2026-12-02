import { describe, it, expect } from 'vitest'
import headerLockup from '../public/brand/header-lockup.svg?raw'
import { certificateSvg, type CreatorCertificate } from '../src/modules/music-events/certificate'
const certificate: CreatorCertificate = { id:'id', number:'NYC-C-test', creatorName:'Alex Morgan', songTitle:'My New York Dream', workId:'private-work', issuedAt:'2026-12-10T02:00:00Z', acknowledged:false }
describe('summit certificate export', () => {
  it('exports personal details without a redeemable pickup code or private work link', () => {
    const svg=certificateSvg(certificate)
    expect(svg).toContain('Alex Morgan'); expect(svg).toContain('My New York Dream')
    expect(svg).toContain('December 2026'); expect(svg).toContain('NYC-C-test')
    expect(svg).not.toContain('private-work'); expect(svg).not.toContain('/api/')
  })
  it('escapes user text so names and song titles cannot add active SVG elements', () => {
    const svg=certificateSvg({...certificate,creatorName:'<script>alert(1)</script>',songTitle:'A & B <image href="evil" />'})
    expect(svg).not.toContain('<script>'); expect(svg).not.toContain('<image href="evil"')
    expect(svg).toContain('&lt;script&gt;'); expect(svg).toContain('A &amp; B')
  })
  it('embeds the homepage logo so the saved certificate can render it offline', () => {
    const artwork = certificateSvg(certificate)
    expect(artwork.includes(headerLockup.trim())).toBe(true)
    expect(artwork).not.toContain('/brand/header-lockup.svg')
  })
})
