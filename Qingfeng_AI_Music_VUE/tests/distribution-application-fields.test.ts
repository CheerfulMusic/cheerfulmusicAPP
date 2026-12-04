// @vitest-environment happy-dom
import { createApp, h, nextTick, reactive, type App } from 'vue'
import { afterEach, expect, test, vi } from 'vitest'
import DistributionDraft from '../src/modules/distribution/DistributionDraft.vue'
import { releaseCountryLabel, releaseGenreLabel } from '../src/modules/distribution/application-fields'
import type { Draft, Order } from '../src/modules/distribution/api'
import { setLocale } from '../src/shared/i18n'

const initial: Draft = {
  title: '测试录音', artist: '', language: '', genre: '', lyricist: '', composer: '', explicit: null,
  requestedDate: '', applicant: '', email: '', country: '', applicantGender: '',
  hasArtistProfiles: null, artistProfileUrls: {}, rights: '', coverRights: '', recordingOwner: '',
  compositionOwner: '', aiUses: [], authorizationVersion: '',
}
let app: App | undefined
afterEach(() => {
  app?.unmount()
  document.body.innerHTML = ''
})

function mount(values: Partial<Draft> = {}, onReview?: () => void, cover: Order['cover'] = null) {
  setLocale('zh-CN')
  const draft = reactive({ ...initial, ...values })
  const order: Order = {
    id: 'application', revision: 0, recording: { workId: 'work', assetId: 'song', title: draft.title, version: 1, coverId: null },
    platforms: [], currency: 'CNY', totalMinor: 0, payment: 'PAID', review: 'DRAFT', draft,
    cover, evidence: null, reviewNote: null, events: [], createdAt: '',
  }
  app = createApp({ render: () => h(DistributionDraft, { modelValue: draft, order, authorizationVersion: 'test', busy: false, onReview }) })
  app.mount(document.body.appendChild(document.createElement('div')))
  return draft
}

const genre = () => document.querySelector<HTMLSelectElement>('[aria-label="曲风"]')!
const country = () => document.querySelector<HTMLSelectElement>('[aria-label="国家或地区"]')!
const gender = () => document.querySelector<HTMLSelectElement>('[aria-label="性别"]')!
async function openApplicant() {
  const tab = [...document.querySelectorAll<HTMLButtonElement>('.distribution-tabs button')].find(button => button.textContent === '申请人信息')
  tab!.click()
  await nextTick()
}
function select(input: HTMLSelectElement, value: string) {
  input.value = value
  input.dispatchEvent(new Event('change', { bubbles: true }))
}

test('presents the requested form fields and captures the selected genre and country', async () => {
  const draft = mount()
  expect(document.body.textContent).toContain('个人艺人名称')
  expect(document.body.textContent).not.toContain('显式内容')
  expect(document.querySelector('input[type="date"]')).toBeNull()
  expect(genre().textContent).toContain('华语流行')
  expect(genre().textContent).toContain('欧美流行')
  expect(genre().textContent).toContain('爵士')
  expect([...genre().options].some(option => option.value === 'pop')).toBe(false)
  select(genre(), 'global-pop')
  expect(draft.genre).toBe('global-pop')
  expect(releaseGenreLabel(draft.genre)).toBe('欧美流行')

  await openApplicant()
  expect(document.body.textContent).toContain('申请人真实姓名')
  expect(document.body.textContent).not.toContain('主体名称')
  expect(gender().required).toBe(true)
  expect([...gender().options].filter(option => !option.disabled).map(option => option.textContent)).toEqual(['男', '女'])
  expect(gender().checkValidity()).toBe(false)
  select(gender(), 'female')
  expect(draft.applicantGender).toBe('female')
  expect(country().required).toBe(true)
  select(country(), 'CN')
  expect(draft.country).toBe('CN')
  expect(releaseCountryLabel(draft.country)).toBe('中国')
})

test('retains an existing draft’s original genre, country, and stored date', async () => {
  const draft = mount({ genre: 'pop', country: '中国', requestedDate: '2026-10-17', applicantGender: 'undisclosed' })
  expect(genre().selectedOptions[0]?.textContent).toBe('流行（原分类）')
  expect(document.querySelector('input[type="date"]')).toBeNull()
  await openApplicant()
  expect(country().value).toBe('中国')
  expect(gender().value).toBe('')
  expect(gender().checkValidity()).toBe(false)
  expect(draft.applicantGender).toBe('undisclosed')
  expect(draft.requestedDate).toBe('2026-10-17')
})

test('moves through the form and skips artwork without blocking review', async () => {
  const review = vi.fn()
  const draft = mount({
    artist: '艺人', language: 'zh', genre: 'mandopop', applicant: '申请人',
    email: 'artist@example.test', country: 'CN', applicantGender: 'female',
    rights: 'owned', recordingOwner: '权利人', compositionOwner: '权利人',
    authorizationVersion: 'test',
  }, review)
  const next = () => document.querySelector<HTMLButtonElement>('button[type="submit"]')!.click()
  expect(document.body.textContent).toContain('发行封面（选填）')
  next()
  await nextTick()
  expect(gender().value).toBe('female')
  next()
  await nextTick()
  expect(document.querySelector('[aria-label="封面权利来源"]')).toBeNull()
  expect(document.querySelector('input[value="artwork"]')).toBeNull()
  next()
  expect(review).toHaveBeenCalledOnce()
  expect(draft.coverRights).toBe('operator')
  expect(draft.explicit).toBeNull()
})

test('keeps the three fixed AI contributions checked and toggles only artwork', async () => {
  const draft = mount({ aiUses: ['artwork'] }, undefined, { name: 'cover.jpg', width: 3000, height: 3000 })
  const tab = [...document.querySelectorAll<HTMLButtonElement>('.distribution-tabs button')]
    .find(button => button.textContent === '版权与发行授权')
  tab!.click()
  await nextTick()

  const option = (name: string) => document.querySelector<HTMLInputElement>('input[value="' + name + '"]')!
  for (const name of ['writing', 'voice', 'production']) {
    expect(option(name).checked).toBe(true)
    expect(option(name).disabled).toBe(true)
  }

  const artwork = option('artwork')
  expect(artwork.disabled).toBe(false)
  expect(artwork.checked).toBe(true)
  artwork.click()
  expect(draft.aiUses).toEqual(['writing', 'voice', 'production'])
  await nextTick()
  artwork.click()
  expect(draft.aiUses).toEqual(['writing', 'voice', 'production', 'artwork'])
})
