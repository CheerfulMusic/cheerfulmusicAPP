// @vitest-environment happy-dom
import { mount } from '@vue/test-utils'
import { h } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { expect, it, vi } from 'vitest'
import App from '../src/app/App.vue'

vi.mock('../src/shared/player/listening-session', () => ({ installListeningSession: () => () => {} }))
vi.mock('/brand/header-lockup.svg', () => ({ default: '/brand/header-lockup.svg' }))
vi.mock('/brand/logo-symbol.svg', () => ({ default: '/brand/logo-symbol.svg' }))

it.each([['/', 'home'], ['/create', 'studio'], ['/account', 'identity']])(
  'renders %s without waiting for beta admission',
  async (path, name) => {
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path, name, component: { name: 'PublicAppPage', render: () => h('main', 'Public app content') } }],
    })
    await router.push(path)
    const fetch = vi.fn()
    vi.stubGlobal('fetch', fetch)
    const wrapper = mount(App, {
      global: {
        plugins: [router],
        renderStubDefaultSlot: true,
        stubs: {
          PremiumWebLayout: true,
          AppLayout: true,
          LazyLoginModal: true,
          GuestListeningDialog: true,
          WelcomeModal: true,
          QuickCompletionNotice: true,
          AnalyticsConsentBanner: true,
          BrowserDownloadHelp: true,
        },
      },
    })
    try {
      expect(wrapper.get('main').text()).toBe('Public app content')
      expect(wrapper.find('lazy-login-modal-stub').exists()).toBe(true)
      expect(fetch).not.toHaveBeenCalled()
    } finally {
      wrapper.unmount()
      vi.unstubAllGlobals()
    }
  },
)
