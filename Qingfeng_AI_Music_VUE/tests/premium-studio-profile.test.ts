// @vitest-environment happy-dom
import { existsSync } from 'node:fs'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import PremiumStudioDialog from '../src/modules/works/components/PremiumStudioDialog.vue'
import { setLocale } from '../src/shared/i18n'

afterEach(() => vi.restoreAllMocks())

it.each([
  { locale: 'en', chinese: 'Chinese PDF', english: 'English PDF', chineseName: 'in Chinese', englishName: 'in English' },
  { locale: 'zh-CN', chinese: '中文版 PDF', english: '英文版 PDF', chineseName: '中文版', englishName: '英文版' },
] as const)('shows both company profile downloads in $locale', ({ locale, chinese, english, chineseName, englishName }) => {
  setLocale(locale)
  const wrapper = mount(PremiumStudioDialog, {
    props: { open: true },
    global: { plugins: [createPinia()] },
    attachTo: document.body,
  })

  try {
    expect(wrapper.findAll('.premium-profile-downloads a')).toHaveLength(2)
    for (const { language, label, name } of [
      { language: 'zh', label: chinese, name: chineseName },
      { language: 'en', label: english, name: englishName },
    ]) {
      const link = wrapper.get(`.premium-profile-downloads a[href*="company-profile-${language}-"]`)
      expect(link.text()).toContain(label)
      expect(link.attributes('aria-label')).toContain(name)
      expect(link.attributes('download')).toMatch(/\.pdf$/)
      const href = link.attributes('href')
      expect(href).toMatch(/^\/media\/premium-studio\/[^/]+\.pdf$/)
      expect(existsSync('public' + href)).toBe(true)
    }
  } finally {
    wrapper.unmount()
  }
})

it.each([
  { locale: 'zh-CN', title: '基础版定制', features: ['提供录音棚', '专业修音', 'AI伴奏'] },
  { locale: 'en', title: 'Basic custom production', features: ['Recording studio access', 'Professional vocal tuning', 'AI backing track'] },
] as const)('shows the US$999 plan and uses its details in the consultation email in $locale', async ({ locale, title, features }) => {
  setLocale(locale)
  const wrapper = mount(PremiumStudioDialog, {
    props: { open: true },
    global: { plugins: [createPinia()] },
  })

  try {
    const cards = wrapper.findAll('.premium-plan')
    expect(cards.map(card => card.get('.premium-price').text())).toEqual([
      'US$999', locale === 'zh-CN' ? 'US$4,000起' : 'US$4,000 and up', 'US$20,000',
    ])
    const basic = cards[0]!
    expect(basic.get('.premium-plan-name').text()).toBe(title)
    expect(basic.findAll('.premium-features > span').map(feature => feature.text())).toEqual(features)

    await basic.get('input').setValue(true)
    expect(wrapper.find('a[href^="mailto:"]').exists()).toBe(false)
    await wrapper.get('.premium-summary button').trigger('click')
    const href = wrapper.get('a.premium-primary').attributes('href') ?? ''
    expect(href).toMatch(/^mailto:/)
    const email = new URL(href)
    const body = email.searchParams.get('body')
    expect(body).toContain(title)
    expect(body).toContain('US$999')
    expect(body).toContain(features.join(' / '))
  } finally {
    wrapper.unmount()
  }
})

it.each(['zh-CN', 'en'] as const)('previews each plan and preserves Unicode and reserved characters with CRLF in %s', async locale => {
  setLocale(locale)
  const title = '雨后 & New York + 100% #?= 🎵\r\nBcc: not-a-header'
  const wrapper = mount(PremiumStudioDialog, {
    props: { open: true, title }, global: { plugins: [createPinia()] }, attachTo: document.body,
  })
  try {
    expect(wrapper.get('.premium-summary button').attributes()).toHaveProperty('disabled')
    for (const [index, price] of ['US$999', 'US$4,000', 'US$20,000'].entries()) {
      await wrapper.findAll('.premium-plan input')[index]!.setValue(true)
      await wrapper.get('.premium-summary button').trigger('click')
      expect(document.activeElement).toBe(wrapper.get('.premium-email .premium-back').element)
      const href = wrapper.get('a.premium-primary').attributes('href')!
      const email = new URL(href)
      const subject = (wrapper.get('#premium-email-subject').element as HTMLInputElement).value
      const body = (wrapper.get('#premium-email-body').element as HTMLTextAreaElement).value
      expect(email.pathname).toBe('labelmanager@cheerfulmusic.co.uk')
      expect(Array.from(email.searchParams.keys())).toEqual(['subject', 'body'])
      expect(email.hash).toBe('')
      expect(email.searchParams.get('subject')).toBe(subject)
      expect(subject).toContain(title.replace(/[\r\n]+/g, ' '))
      expect(subject).not.toMatch(/[\r\n]/)
      expect(email.searchParams.get('body')).toBe(body.replace(/\r\n|\r|\n/g, '\r\n'))
      expect(body).toContain(title.replace(/\r\n/g, '\n'))
      expect(body).toContain(price)
      expect(href).toContain('%0D%0A')
      expect(href).not.toMatch(/(?<!%0D)%0A/)
      expect(href).not.toContain('%25E')
      await wrapper.get('dialog').trigger('cancel')
      expect(wrapper.find('.premium-email').exists()).toBe(false)
      expect(wrapper.emitted('close')).toBeUndefined()
      expect(document.activeElement).toBe(wrapper.get('.premium-summary button').element)
    }
    await wrapper.setProps({ open: false })
    await wrapper.setProps({ open: true })
    expect(wrapper.find('.premium-email').exists()).toBe(false)
  } finally { wrapper.unmount() }
})

it('copies plain text and selects each field for manual copying when clipboard permission is denied', async () => {
  setLocale('zh-CN')
  const copy = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue(undefined)
  const wrapper = mount(PremiumStudioDialog, {
    props: { open: true, title: '晚风 & You 🎵' }, global: { plugins: [createPinia()] }, attachTo: document.body,
  })
  try {
    await wrapper.get('.premium-plan input').setValue(true)
    await wrapper.get('.premium-summary button').trigger('click')
    const fields = wrapper.findAll('.premium-email-field')
    for (const field of fields) {
      const input = field.get('input, textarea').element as HTMLInputElement | HTMLTextAreaElement
      await field.get('button').trigger('click')
      await flushPromises()
      expect(copy).toHaveBeenLastCalledWith(input.value)
      expect(wrapper.get('[role="status"]').text()).toContain('已复制')
      copy.mockRejectedValueOnce(new DOMException('Not allowed', 'NotAllowedError'))
      await field.get('button').trigger('click')
      await flushPromises()
      expect(document.activeElement).toBe(input)
      expect(input.selectionStart).toBe(0)
      expect(input.selectionEnd).toBe(input.value.length)
      expect(wrapper.get('[role="status"]').text()).toContain('手动复制')
    }
  } finally { wrapper.unmount() }
})

it('reveals the body for manual copying when the existing copy-brief shortcut has no clipboard API', async () => {
  setLocale('en')
  vi.spyOn(navigator, 'clipboard', 'get').mockReturnValue(undefined as unknown as Clipboard)
  const wrapper = mount(PremiumStudioDialog, {
    props: { open: true }, global: { plugins: [createPinia()] }, attachTo: document.body,
  })
  try {
    await wrapper.get('.premium-plan input').setValue(true)
    await wrapper.get('.premium-contact button').trigger('click')
    await flushPromises()
    const body = wrapper.get('#premium-email-body').element as HTMLTextAreaElement
    expect(document.activeElement).toBe(body)
    expect(body.selectionEnd).toBe(body.value.length)
    expect(wrapper.get('[role="status"]').text()).toContain('Could not copy automatically')
  } finally { wrapper.unmount() }
})
