import { installCreationLoginGate } from '../../shared/identity/creation-login-gate'
import { createRouter, createWebHashHistory, createWebHistory } from 'vue-router'
import { platform } from '../../platform'
import { scrollBehavior } from './scroll'
import { homePaths } from '../../shared/i18n/home-seo'
import { discoverPaths } from '../../shared/i18n/site-seo'
import { siteGuidePaths } from '../../shared/i18n/site-guides'
import SeoLanding from '../layouts/SeoLanding.vue'
import { distributionAvailable } from '../../modules/distribution/api'
import { newYorkSummit } from '../../modules/music-events/event'

export const router = createRouter({
  history: platform.kind === 'web' ? createWebHistory() : createWebHashHistory(),
  scrollBehavior,
  routes: [
    { path: '/help', name: 'help', component: () => import('../pages/HelpPage.vue') },
    ...(platform.kind === 'web' ? siteGuidePaths.map(path => ({
      path,
      component: SeoLanding,
      props: { path },
      meta: { publicGuide: true },
    })) : []),
    ...(platform.kind === 'web' ? [] : [
      { path: '/', redirect: { name: 'native-listen' } },
      { path: '/listen/:token?', name: 'native-listen', component: () => import('../../platform/native/NativeListeningPage.vue') },
    ]),
    { path: platform.kind === 'web' ? '/' : '/home', name: 'home', alias: platform.kind === 'web' ? homePaths['zh-CN'] : undefined, component: () => import('../../modules/home/pages/PremiumHomePage.vue') },
    ...(platform.kind === 'web' ? [{
      path: newYorkSummit.path,
      name: 'music-event',
      component: () => import('../../modules/music-events/EventPage.vue'),
      props: { event: newYorkSummit },
    }, {
      path: '/newyork/artists',
      name: 'summit-artists',
      component: () => import('../../modules/music-events/SummitArtistsPage.vue'),
    }] : []),
    { path: '/create', name: 'studio', component: () => import('../../modules/studio/pages/DraftStudioPage.vue') },
    { path: '/create/photo', name: 'photo-studio', component: () => import('../../modules/studio/pages/PhotoStudioPage.vue'),
      props: route => {
        const workId = typeof route.query.work === 'string' ? route.query.work : undefined
        return { workId, key: workId }
      } },
    { path: '/agent', name: 'agent', component: () => import('../../modules/agent/pages/AgentStudioPage.vue') },
    { path: '/works', name: 'works', component: () => import('../../modules/works/pages/WorkLibraryPage.vue') },
    { path: '/works/:id', name: 'work-detail', component: () => import('../../modules/works/pages/WorkDetailPage.vue') },
    ...(distributionAvailable ? [
      { path: '/distribution', name: 'distribution', component: () => import('../../modules/distribution/DistributionPage.vue') },
      { path: '/distribution/mine', name: 'distribution-list', component: () => import('../../modules/distribution/DistributionPage.vue') },
      { path: '/distribution/orders/:id', name: 'distribution-detail', component: () => import('../../modules/distribution/DistributionPage.vue') },
      { path: '/distribution/orders/:id/apply', name: 'distribution-apply', component: () => import('../../modules/distribution/DistributionPage.vue') },
    ] : []),
    { path: '/gift/:token', name: 'gift', component: () => import('../../modules/gift/pages/PublicGiftPage.vue') },
    { path: '/account', name: 'identity', component: () => import('../../modules/identity/pages/IdentityPage.vue') },
    { path: '/account/orders', name: 'account-orders', component: () => import('../../modules/identity/components/CreditsPanel.vue'), props: { mode: 'orders' } },
    { path: '/account/credits', name: 'credit-history', component: () => import('../../modules/identity/pages/CreditHistoryPage.vue') },
    { path: '/profile', name: 'artist-profile', component: () => import('../../modules/artist/pages/MyArtistProfilePage.vue') },
    { path: '/artist/:id', name: 'artist-home', component: () => import('../../modules/artist/pages/PublicArtistPage.vue') },
    { path: '/artist/:id/albums/:album', name: 'artist-album', component: () => import('../../modules/artist/pages/PublicAlbumPage.vue') },
    { path: '/discover', name: 'discover', alias: platform.kind === 'web' ? discoverPaths.en : undefined, props: { publicEntry: platform.kind === 'web' }, component: () => import('../../modules/artist/pages/DiscoverPage.vue') },
    { path: '/discover/songs/:id/:version', name: 'discover-song', alias: platform.kind === 'web' ? '/en/discover/songs/:id/:version' : undefined, component: () => import('../../modules/artist/pages/DiscoverSongPage.vue') },
    { path: '/legal/terms', component: { render: () => null }, beforeEnter: () => { window.location.replace('/legal/terms.html'); return false } },
    { path: '/legal/privacy', component: { render: () => null }, beforeEnter: () => { window.location.replace('/legal/privacy.html'); return false } },
    { path: '/recharge', name: 'recharge', component: () => import('../../modules/identity/pages/RechargePage.vue') },
    { path: '/analytics', name: 'analytics', component: () => import('../../modules/analytics/pages/AnalyticsPage.vue') },
    ...(import.meta.env.DEV ? [{ path: '/payment-preview', name: 'payment-preview', component: () => import('../../modules/identity/pages/PaymentPreviewPage.vue') }] : []),
    { path: '/:pathMatch(.*)*', name: 'not-found', component: () => import('../pages/NotFoundPage.vue') },
  ],
})

router.beforeEach(to => {
  if (to.name === 'recharge' && (to.query.stripe_session_id !== undefined || to.query.stripe_cancelled !== undefined)) {
    const { stripe_session_id, stripe_cancelled, ...query } = to.query
    if (stripe_session_id !== undefined) query.checkout_session_id ??= stripe_session_id
    if (stripe_cancelled !== undefined) query.checkout_cancelled ??= stripe_cancelled
    return { path: to.path, query, hash: to.hash, replace: true }
  }
  if (to.name === 'identity' && (to.hash === '#payment-orders' || to.query.paypal_order !== undefined || to.query.paypal_cancel !== undefined)) {
    return { name: 'account-orders', query: to.query, replace: true }
  }
})
installCreationLoginGate(router)

if (platform.kind !== 'web') {
  const handleOpen = async () => {
    if (document.hidden) return
    const { receiveOpenedSong } = await import('../../platform/native/wechat-music')
    await receiveOpenedSong(token => { void router.push({ name: 'native-listen', params: { token } }) })
  }
  void router.isReady().then(handleOpen)
  document.addEventListener('visibilitychange', handleOpen)
  window.addEventListener('focus', handleOpen)
}
