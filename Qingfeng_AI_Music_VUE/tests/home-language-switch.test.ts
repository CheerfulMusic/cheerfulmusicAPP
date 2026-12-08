// @vitest-environment happy-dom
import { flushPromises, mount, shallowMount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { expect, it, vi } from 'vitest'
import PremiumWebLayout from '../src/app/layouts/PremiumWebLayout.vue'
import HomeHero from '../src/modules/home/components/HomeHero.vue'
import LanguageSwitcher from '../src/shared/i18n/LanguageSwitcher.vue'
import { locale, setLocale, updatePageLocale } from '../src/shared/i18n'
import { homePaths, homeSeo } from '../src/shared/i18n/home-seo'

vi.mock('/brand/headline-own-song-regular.svg', () => ({ default: '/brand/headline-own-song-regular.svg' }))
vi.mock('/brand/header-lockup.svg', () => ({ default: '/brand/header-lockup.svg' }))
vi.mock('/brand/logo-symbol.svg', () => ({ default: '/brand/logo-symbol.svg' }))

function createTestRouter() {
  const component = { template: '<main />' }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'home', alias: '/zh/', component },
      { path: '/discover', name: 'discover', alias: '/en/discover', component },
      { path: '/create', name: 'studio', component },
      { path: '/works', name: 'works', component },
    ],
  })
  router.afterEach((to, _from, failure) => { if (!failure) updatePageLocale(to.path) })
  return router
}

it('switches homepages in both directions while preserving the query and fragment', async () => {
  const router = createTestRouter()
  setLocale('zh-CN')
  await router.push('/?utm_source=search#how')
  const wrapper = mount(LanguageSwitcher, { global: { plugins: [router] } })
  const hero = mount(HomeHero, { props: { brand: '青妙Ai' }, global: { stubs: { RouterLink: true } } })
  try {
    for (const [language, tabTitle] of [['zh-CN', '青妙Ai'], ['en', homeSeo.en.title]] as const) {
      const button = wrapper.get(`button[lang="${language}"]`)
      await button.trigger('click')
      await flushPromises()
      await hero.setProps({ brand: homeSeo[language].brand })
      expect(router.currentRoute.value.fullPath).toBe(homePaths[language] + '?utm_source=search#how')
      expect(document.documentElement.lang).toBe(language)
      expect(document.title).toBe(tabTitle)
      expect(document.querySelector('meta[property="og:title"]')?.getAttribute('content')).toBe(homeSeo[language].title)
      expect(document.querySelector('meta[property="og:site_name"]')?.getAttribute('content')).toBe(homeSeo[language].searchName)
      expect(button.attributes('aria-pressed')).toBe('true')
      expect(hero.get('.p-intro-description').text()).toContain(language === 'en' ? homeSeo.en.searchDescription : homeSeo[language].brand)
      expect(hero.findAll('h1')).toHaveLength(1)
      expect(hero.get('h1').attributes('id')).toBe('home-hero-title')
      expect(hero.find('.home-product-title').exists()).toBe(false)
      expect(hero.findAll('h1 > span').map(line => line.text())).toEqual(language === 'en'
        ? ['cheerfulmusic Ai', 'Everyone Can Be a Creator']
        : ['做自己的歌', 'Everyone Can Be a Creator'])
      expect(hero.find('.p-reassurance').exists()).toBe(false)
    }
  } finally {
    hero.unmount()
    wrapper.unmount()
  }
})

it('keeps the language switch in the mobile header on the home and inner pages', async () => {
  vi.stubGlobal('matchMedia', () => Object.assign(new EventTarget(), { matches: true }))
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ enabled: false, authenticated: false })))
  const router = createTestRouter()
  setLocale('zh-CN')
  await router.push('/?utm_source=search#how')
  const wrapper = shallowMount(PremiumWebLayout, {
    global: { plugins: [createPinia(), router], stubs: { LanguageSwitcher: false } },
  })
  try {
    for (const language of ['zh-CN', 'en'] as const) {
      expect(wrapper.find('.consumer-mobile-menu').exists()).toBe(false)
      await wrapper.get(`.consumer-header .language-switch button[lang="${language}"]`).trigger('click')
      await flushPromises()
      expect(router.currentRoute.value.fullPath).toBe(homePaths[language] + '?utm_source=search#how')
    }
    await wrapper.get('.mobile-menu-toggle').trigger('click')
    expect(wrapper.get('.consumer-mobile-menu').find('.language-switch').exists()).toBe(false)

    await router.push('/create?draft=test-draft')
    await wrapper.get('.consumer-header .language-switch button[lang="zh-CN"]').trigger('click')
    expect(router.currentRoute.value.fullPath).toBe('/create?draft=test-draft')
    expect(locale.value).toBe('zh-CN')
    await wrapper.get('.mobile-menu-toggle').trigger('click')
    expect(wrapper.get('.consumer-mobile-menu').find('.language-switch').exists()).toBe(false)

    await router.push('/discover?q=rock#discover-tracks')
    await wrapper.get('.consumer-header .language-switch button[lang="en"]').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/en/discover?q=rock#discover-tracks')
  } finally {
    wrapper.unmount()
    vi.unstubAllGlobals()
    setLocale('zh-CN')
  }
})

it('uses the selected music community URL and preserves a search query and fragment', async () => {
  const router = createTestRouter()
  setLocale('zh-CN')
  await router.push('/en/discover?q=rock#discover-tracks')
  const wrapper = mount(LanguageSwitcher, { global: { plugins: [router] } })
  try {
    expect(locale.value).toBe('en')
    for (const [language, path] of [['zh-CN', '/discover'], ['en', '/en/discover']] as const) {
      await wrapper.get(`button[lang="${language}"]`).trigger('click')
      await flushPromises()
      expect(router.currentRoute.value.fullPath).toBe(path + '?q=rock#discover-tracks')
      expect(document.documentElement.lang).toBe(language)
      expect(document.title).toBe(homeSeo[language].tabTitle)
      expect(document.querySelector('link[rel="canonical"]')?.getAttribute('href')).toBe('https://cheerfulmusic.com' + path)
    }
  } finally {
    wrapper.unmount()
  }
})

it.each(['/create?draft=test-draft', '/works?filter=all'])('keeps the localized tab title when leaving the homepage for %s', async path => {
  const router = createTestRouter()
  await router.push('/zh/')
  await router.push(path)
  const wrapper = mount(LanguageSwitcher, { global: { plugins: [router] } })
  try {
    expect(wrapper.find('a').exists()).toBe(false)
    expect(document.title).toBe('青妙Ai')
    for (const [language, tabTitle] of [['en', 'cheerfulmusicAi'], ['zh-CN', '青妙Ai']] as const) {
      const button = wrapper.get(`button[lang="${language}"]`)
      await button.trigger('click')
      expect(router.currentRoute.value.fullPath).toBe(path)
      expect(button.attributes('aria-pressed')).toBe('true')
      expect(locale.value).toBe(language)
      expect(document.title).toBe(tabTitle)
    }
  } finally {
    wrapper.unmount()
    setLocale('zh-CN')
  }
})
