import assert from 'node:assert/strict'
import test from 'node:test'
import { layoutDiff, layoutHasVisibleItems, move, paymentMethodName, placementVersion, publicSongMediaUrl, slotLabel } from '../src/model.ts'

test('shows the payment method for known channels and a neutral label for unrecognised codes', () => {
  for (const code of ['CARD', 'stripe_card']) assert.equal(paymentMethodName(code), '银行卡')
  for (const code of ['WECHAT_PAY', 'STRIPE_WECHAT_PAY']) assert.equal(paymentMethodName(code), '微信支付')
  for (const code of ['Stripe', 'Stripie', 'UNKNOWN_CHANNEL']) assert.equal(paymentMethodName(code), '付款方式未记录')
})

test('uses the public site for published song artwork and audio on the hosted admin', () => {
  const cover = '/api/public/artists/artist-id/songs/song-id/3/cover?v=5'
  const audio = '/api/public/artists/artist-id/songs/song-id/3/audio'
  assert.equal(publicSongMediaUrl(cover, 'admin.cheerfulmusic.com'), 'https://cheerfulmusic.com' + cover)
  assert.equal(publicSongMediaUrl(audio, 'admin.cheerfulmusic.com', 'https://preview.example.com'), 'https://preview.example.com' + audio)
  assert.equal(publicSongMediaUrl(cover, '127.0.0.1'), cover)
  const uploadedCover = '/api/admin/catalog/uploads/upload-id/cover?v=1'
  assert.equal(publicSongMediaUrl(uploadedCover, 'admin.cheerfulmusic.com'), uploadedCover)
  const cdnCover = 'https://cdn.example.com/song.jpg'
  assert.equal(publicSongMediaUrl(cdnCover, 'admin.cheerfulmusic.com'), cdnCover)
})

test('uses the public media origin for summit sample covers and audio without moving other samples', () => {
  const cover = '/media/recommendations/nyc-summit-avenue-at-4-am-artwork-07a702c75de4-cover.jpg'
  const audio = '/media/recommendations/nyc-summit-avenue-at-4-am-e7d2c4adf8bc-original.mp3'
  assert.equal(publicSongMediaUrl(cover, 'admin.cheerfulmusic.com'), 'https://cheerfulmusic.com' + cover)
  assert.equal(publicSongMediaUrl(audio + '?v=1', 'admin.cheerfulmusic.com'), 'https://cheerfulmusic.com' + audio + '?v=1')
  assert.equal(publicSongMediaUrl(cover, 'localhost'), cover)
  const other = '/media/recommendations/summer-on-repeat-d8a226ab9537-cover.jpg'
  assert.equal(publicSongMediaUrl(other, 'admin.cheerfulmusic.com'), other)
})

test('routes published replacement covers to the public host while private previews remain on the admin', () => {
  const path = '/api/public/editorial/banner-images/new-cover'
  assert.equal(publicSongMediaUrl(path, 'admin.cheerfulmusic.com'), 'https://cheerfulmusic.com' + path)
  assert.equal(publicSongMediaUrl(path, 'localhost'), path)
  const preview = '/api/admin/carousel/banner-images/new-cover'
  assert.equal(publicSongMediaUrl(preview, 'admin.cheerfulmusic.com'), preview)
})

test('routes the managed event artwork to the public site on the hosted admin', () => {
  const cover = '/brand/events/new-york-2026/skyline.webp'
  assert.equal(publicSongMediaUrl(cover, 'admin.cheerfulmusic.com'), 'https://cheerfulmusic.com' + cover)
  assert.equal(publicSongMediaUrl(cover, 'localhost'), cover)
})

test('moves a row without changing the original and ignores invalid moves', () => {
  const items = ['a', 'b', 'c']
  assert.deepEqual(move(items, 0, 2), ['b', 'c', 'a'])
  assert.deepEqual(items, ['a', 'b', 'c'])
  assert.deepEqual(move(items, 0, 3), items)
})
test('publishing submits both the draft and current published revisions', () => {
  assert.deepEqual(placementVersion({ key: 'discover.featured', revision: 4, publishedVersion: 2,
    draft: { enabled: true, items: [] } }), { expectedDraftRevision: 4, expectedPublishedVersion: 2 })
  assert.equal(slotLabel('home.trending.electronic'), '首页 · 电子')
})
test('distinguishes replacements from moves and keeps repeated songs in distinct display groups', () => {
  const ref = (id: string) => ({ source: 'SAMPLE' as const, id, version: 0 })
  const a = ref('a'), b = ref('b'), c = ref('c'), d = ref('d')
  const before = { enabled: true, items: [a, b, c] }
  assert.deepEqual(layoutDiff(before, { enabled: true, items: [a, d, c] }),
    { enabledChanged: false, bannerChanged: [], displayChanged: [], added: [d], removed: [b], reordered: [] })
  assert.deepEqual(layoutDiff(before, { enabled: true, items: [c, b, a] }).reordered, [c, a])
  const edited = { ...a, displayTitle: '推荐名称', coverImage: 'replacement-image' }
  assert.deepEqual(layoutDiff(before, { enabled: true, items: [edited, b, c] }).displayChanged, [edited])
  const wide = { ...a, group: 'wide' as const }
  assert.deepEqual(layoutDiff({ enabled: true, items: [a, wide, b] }, { enabled: true, items: [a, b, wide] }).reordered, [])
  assert.equal(layoutDiff(before, { ...before, enabled: false }).enabledChanged, true)
  assert.deepEqual(layoutDiff({ enabled: true, items: [a, wide] }, { enabled: true, items: [a] }).removed, [wide])
  const start = '2026-11-26T12:00:00Z'
  const end = '2026-11-27T12:00:00Z'
  const scheduled = { ...a, banner: { startsAt: start, endsAt: end } }
  const layout = { enabled: true, items: [scheduled] }
  assert.deepEqual(layoutDiff({ enabled: true, items: [a] }, layout).bannerChanged, [scheduled])
  assert.equal(layoutHasVisibleItems(layout, Date.parse(start) - 1), false)
  assert.equal(layoutHasVisibleItems(layout, Date.parse(start)), true)
  assert.equal(layoutHasVisibleItems(layout, Date.parse(end)), false)
})
