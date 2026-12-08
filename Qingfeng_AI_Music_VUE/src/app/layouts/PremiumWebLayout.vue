<script setup lang="ts">
import { t, locale, discoverHref } from '../../shared/i18n/index'
import { english } from '../../shared/i18n/en'
import { homePaths } from '../../shared/i18n/home-seo'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import GlobalPlayer from '../../shared/player/GlobalPlayer.vue'
import { usePlayer } from '../../shared/player/store'
import BrandLogo from '../../shared/ui/BrandLogo.vue'
import SiteFooter from './SiteFooter.vue'
import NavIcon from '../../shared/ui/NavIcon.vue'
import LanguageSwitcher from '../../shared/i18n/LanguageSwitcher.vue'
import MobileCreditEntry from '../../shared/ui/MobileCreditEntry.vue'
import RewardsMenu from '../../shared/ui/RewardsMenu.vue'
import UserAccountMenu from '../../shared/ui/UserAccountMenu.vue'
import { accountState, ensureAccountState, refreshAccountState } from '../../shared/identity/account-state'
import { logtoState, refreshLogtoState } from '../../shared/identity/logto-state'
import { creditBalance, refreshCreditBalance } from '../../shared/identity/credit-balance'
import { showLoginDialog } from '../../shared/identity/login-dialog'
import { distributionPublicEntry } from '../../modules/distribution/api'
import { useAnalyticsNavigationAccess } from '../../modules/analytics/model/navigation-access'

const route = useRoute(), player = usePlayer()
const screen = window.matchMedia('(max-width: 1200px)')
const mobile = ref(screen.matches), menuOpen = ref(false)
const analyticsAllowed = useAnalyticsNavigationAccess(menuOpen)
const compactScreen = window.matchMedia('(max-width:760px)')
const compactHeader = ref(compactScreen.matches)
const menuButton = ref<HTMLButtonElement>(), menu = ref<HTMLElement>()
const desktopNavigation = ref<HTMLElement>(), moreButton = ref<HTMLButtonElement>()
const visibleNavigationCount = ref(Infinity), moreOpen = ref(false)
const isDiscoverSong = computed(() => route.name === 'discover-song')
const isMusicEvent = computed(() => route.name === 'music-event' || route.name === 'summit-artists')
const publicListening = computed(() => route.name === 'gift' || route.name === 'artist-home' || route.name === 'discover' || isDiscoverSong.value || isMusicEvent.value)
const isHome = computed(() => route.name === 'home')
const homePath = computed(() => homePaths[locale.value])
const isAgent = computed(() => route.name === 'agent')
const isDiscover = computed(() => route.name === 'discover' || isDiscoverSong.value)
const hasFullNavigation = computed(() => !publicListening.value || route.name === 'discover')
const isPhotoStudio = computed(() => route.name === 'photo-studio')
const authenticated = computed(() => accountState.value.authenticated || logtoState.value.authenticated)
const navigation = computed(() => [
  { to: '/', label: '首页', icon: 'home' },
  { to: '/create', label: '开始创作', icon: 'home' },
  ...(import.meta.env.DEV ? [{ to: '/agent', label: '智能助手', icon: 'agent' }] : []),
  { to: '/#inspiration', label: '推荐', icon: 'music' },
  { to: discoverHref.value, label: '广场', icon: 'music' },
  ...(distributionPublicEntry ? [{ to: '/distribution', label: '全球发行', icon: 'music' }] : []),
  { to: '/#how', label: '如何制作', icon: 'guide' },
])
const overflowNavigation = computed(() => navigation.value.slice(visibleNavigationCount.value))

function fitNavigation() {
  const nav = desktopNavigation.value
  const button = moreButton.value
  if (!nav?.clientWidth || !button) return
  const widths = Array.from(nav.querySelectorAll(':scope > a'), link => link.getBoundingClientRect().width)
  const gap = parseFloat(getComputedStyle(nav).columnGap) || 0
  const available = nav.clientWidth
  if (widths.reduce((total, width) => total + width, 0) + gap * Math.max(0, widths.length - 1) <= available) {
    visibleNavigationCount.value = widths.length
    moreOpen.value = false
    return
  }
  let used = button.getBoundingClientRect().width
  let count = 0
  for (const width of widths) {
    used += width + gap
    if (used > available) break
    count++
  }
  visibleNavigationCount.value = count
}

watch([desktopNavigation, navigation, locale], ([nav], _previous, cleanup) => {
  if (!nav) {
    visibleNavigationCount.value = Infinity
    moreOpen.value = false
    return
  }
  fitNavigation()
  if (typeof ResizeObserver === 'undefined') {
    window.addEventListener('resize', fitNavigation)
    cleanup(() => window.removeEventListener('resize', fitNavigation))
    return
  }
  const observer = new ResizeObserver(fitNavigation)
  observer.observe(nav)
  nav.querySelectorAll(':scope > a, .site-nav-more-button').forEach(element => observer.observe(element))
  cleanup(() => observer.disconnect())
}, { flush: 'post' })
const isActive = (to: string) => {
  if (to.startsWith('/#')) return route.name === 'home' && route.hash === to.slice(1)
  if (to === '/') return isHome.value && !route.hash
  if (to === '/distribution') return route.path === to || route.path.startsWith(to + '/')
  if (to === '/create') return route.path === to || isPhotoStudio.value
  if (to === discoverHref.value) return route.name === 'discover'
  return route.path === to
}
const navigationTarget = (to: string) =>
  to === '/' || to.startsWith('/#') ? homePath.value + to.slice(1) : to
function resize() {
  mobile.value = screen.matches
  compactHeader.value = compactScreen.matches
  if (mobile.value) moreOpen.value = false
  else menuOpen.value = false
}
async function closeMenu() { menuOpen.value = false; await nextTick(); menuButton.value?.focus() }
function dismissMore(event: PointerEvent) {
  if (moreOpen.value && event.target instanceof Node && !moreButton.value?.parentElement?.contains(event.target)) {
    moreOpen.value = false
  }
}
function onKey(event: KeyboardEvent) {
  if (event.key === 'Escape' && moreOpen.value) {
    event.preventDefault()
    moreOpen.value = false
    moreButton.value?.focus()
    return
  }
  if (!menuOpen.value) return
  if (event.key === 'Escape') { event.preventDefault(); void closeMenu(); return }
  if (event.key !== 'Tab') return
  const items = Array.from(menu.value?.querySelectorAll<HTMLElement>('a,button:not([disabled])') || [])
  const first = items[0], last = items[items.length - 1]
  if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last?.focus() }
  else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first?.focus() }
}
watch(menuOpen, async value => {
  document.body.classList.toggle('navigation-open', value)
  if (value) { await nextTick(); menu.value?.querySelector<HTMLElement>('nav a')?.focus() }
})
watch(() => route.fullPath, () => { menuOpen.value = false; moreOpen.value = false })
watch(() => !!player.current, value => document.body.classList.toggle('has-preview', value), { immediate: true })
async function refreshHeaderCredits() {
  if (!hasFullNavigation.value) return
  if (!authenticated.value) { await refreshCreditBalance(false); return }
  await refreshCreditBalance(true)
}
watch([authenticated, hasFullNavigation], () => { void refreshHeaderCredits() }, { immediate: true })
function refreshAccount() {
  if (!hasFullNavigation.value) return
  void Promise.all([
    refreshAccountState().catch(() => undefined),
    refreshLogtoState().catch(() => undefined),
  ]).then(refreshHeaderCredits)
}
function visibleAccount() { if (document.visibilityState === 'visible') refreshAccount() }
onMounted(() => {
  compactScreen.addEventListener('change', resize)
  screen.addEventListener('change', resize); document.addEventListener('keydown', onKey)
  document.addEventListener('pointerdown', dismissMore)
  // The account page owns its initial read after ensuring the creator session.
  if (route.name !== 'identity' && hasFullNavigation.value) { void ensureAccountState().catch(() => undefined); void refreshLogtoState().catch(() => undefined) }
  window.addEventListener('qingfeng:identity-changed', refreshAccount)
  document.addEventListener('visibilitychange', visibleAccount)
})
onBeforeUnmount(() => {
  compactScreen.removeEventListener('change', resize)
  screen.removeEventListener('change', resize); document.removeEventListener('keydown', onKey)
  document.removeEventListener('pointerdown', dismissMore)
  window.removeEventListener('qingfeng:identity-changed', refreshAccount)
  document.removeEventListener('visibilitychange', visibleAccount)
  document.body.classList.remove('navigation-open', 'has-preview')
})
</script>
<template>
  <div class="music-shell consumer-shell" :class="{'gift-shell':publicListening && !hasFullNavigation, 'home-light-shell':isHome, 'agent-shell':isAgent, 'discover-shell':isDiscover, 'discover-song-shell':isDiscoverSong, 'music-event-shell':isMusicEvent, 'account-shell':route.name === 'identity', 'orders-shell':route.name === 'account-orders', 'recharge-shell':route.name === 'recharge'}">
    <a class="skip-link" href="#main-content">{{ t('跳到主要内容') }}</a>
    <header v-if="!isDiscoverSong && !isMusicEvent" class="consumer-header" :class="{ 'site-navigation-header':hasFullNavigation, 'discover-mobile-header': route.name === 'discover' }">
      <div class="consumer-header-inner">
        <RouterLink class="consumer-brand" :to="homePath" :aria-label="t('Cheerful Music 青风音乐首页')"><BrandLogo :compact="mobile || !hasFullNavigation"/></RouterLink>
        <nav v-if="hasFullNavigation" ref="desktopNavigation" class="consumer-navigation" :aria-label="t('主导航')">
          <RouterLink v-for="(item, index) in navigation" :key="item.to" :to="navigationTarget(item.to)"
            :class="{'is-active':isActive(item.to), 'site-nav-hidden':index >= visibleNavigationCount}"
            :aria-current="isActive(item.to)?'page':undefined">{{ t(item.label) }}</RouterLink>
          <div class="site-nav-more" :class="{'site-nav-hidden':!overflowNavigation.length}">
            <button ref="moreButton" type="button" class="site-nav-more-button" :class="{ 'is-active':overflowNavigation.some(item => isActive(item.to)) }" :aria-expanded="moreOpen" aria-controls="site-nav-overflow" @click="moreOpen=!moreOpen">{{ t('更多') }}<span class="site-nav-chevron" aria-hidden="true"/></button>
            <div v-show="moreOpen" id="site-nav-overflow" class="site-nav-menu">
              <RouterLink v-for="item in overflowNavigation" :key="item.to" :to="navigationTarget(item.to)"
                :class="{'is-active':isActive(item.to)}" :aria-current="isActive(item.to)?'page':undefined" @click="moreOpen=false">{{ t(item.label) }}</RouterLink>
            </div>
          </div>
        </nav>
        <div class="consumer-header-actions">
          <RouterLink v-if="route.name === 'artist-home'" class="consumer-discover-link" :to="discoverHref">{{ t('广场') }}</RouterLink>
          <LanguageSwitcher v-if="isHome || !hasFullNavigation || !compactHeader"/>
          <RouterLink v-if="hasFullNavigation" class="consumer-my-music" :class="{'is-active':route.path.startsWith('/works')}" to="/works" :aria-current="route.path.startsWith('/works') ? 'page' : undefined"><NavIcon name="music"/><span class="navigation-label" data-zh="我的音乐" :data-en="english['我的音乐']"><span>{{ t('我的音乐') }}</span></span></RouterLink>
          <RouterLink v-if="hasFullNavigation" class="consumer-recharge" :class="{'is-active':isActive('/recharge')}" :aria-current="isActive('/recharge') ? 'page' : undefined" to="/recharge"><span class="navigation-label" data-zh="充值" data-en="Credits"><span>{{ locale === 'en' ? 'Credits' : '充值' }}</span></span></RouterLink>
          <RewardsMenu v-if="hasFullNavigation && !compactHeader"/>
          <MobileCreditEntry v-if="hasFullNavigation && compactHeader" :authenticated="authenticated" :balance="creditBalance"/>
          <UserAccountMenu v-if="hasFullNavigation" :navigation-open="menuOpen" @opened="menuOpen=false" />
          <RouterLink v-if="hasFullNavigation && authenticated && creditBalance !== null" class="consumer-credits" to="/recharge" :aria-label="`${t('可用积分')} ${creditBalance}`">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3 14.2 8.8 20 11l-5.8 2.2L12 19l-2.2-5.8L4 11l5.8-2.2L12 3Z"/></svg>
            <strong>{{ creditBalance }}</strong><span class="navigation-label" data-zh="积分" :data-en="english['积分']"><span>{{ t('积分') }}</span></span>
          </RouterLink>
          <button v-if="hasFullNavigation" ref="menuButton" class="mobile-menu-toggle" :aria-expanded="menuOpen" aria-controls="consumer-navigation" :aria-label="menuOpen?t('关闭导航'):t('更多')" @click="menuOpen=!menuOpen"><NavIcon name="menu"/><span class="navigation-label" data-zh="更多" data-en="More"><span>{{ t('更多') }}</span></span></button>
        </div>
      </div>
      <nav v-if="route.name === 'discover'" class="discover-mobile-navigation" :aria-label="t('音乐广场')">
        <RouterLink :to="{ path: discoverHref, hash: '#main-content' }" aria-current="page">{{ t('广场') }}</RouterLink>
        <a href="#discover-artists">{{ t('歌手') }}</a>
        <a class="discover-mobile-playlists" href="#discover-playlists">{{ t('歌单') }}</a>
      </nav>
    </header>
    <template v-if="menuOpen && hasFullNavigation">
      <button class="navigation-backdrop" :aria-label="t('关闭导航')" @click="closeMenu"></button>
      <section id="consumer-navigation" ref="menu" class="consumer-mobile-menu" role="dialog" :aria-label="t('音乐网站导航')" aria-modal="true">
        <div class="consumer-menu-heading"><strong>{{ t('想从哪里开始？') }}</strong><button class="consumer-menu-close" :aria-label="t('关闭导航')" @click="closeMenu"><NavIcon name="close"/></button></div>
        <RouterLink class="consumer-menu-wallet" to="/recharge" :aria-current="isActive('/recharge') ? 'page' : undefined">
          <span><strong>{{ t('我的积分') }}</strong><small v-if="authenticated && creditBalance !== null">{{ t('可用积分') }} {{ creditBalance }}</small></span>
          <span>{{ t('充值积分') }} →</span>
        </RouterLink>
        <nav :aria-label="t('手机导航')">
          <RouterLink v-for="item in navigation" :key="item.to" :to="navigationTarget(item.to)" :class="{'is-active':isActive(item.to)}" :aria-current="isActive(item.to)?'page':undefined"><NavIcon :name="item.icon"/>{{ t(item.label) }}</RouterLink>
          <RouterLink to="/works" :aria-current="route.path.startsWith('/works') ? 'page' : undefined"><NavIcon name="music"/>{{ t('我的音乐') }}</RouterLink>
          <template v-if="authenticated">
            <RouterLink to="/account" :class="{'is-active':route.name==='identity'}"><NavIcon name="account-settings"/>{{ t('账号管理') }}</RouterLink>
            <RouterLink to="/account/orders" :class="{'is-active':route.name==='account-orders'}"><NavIcon name="orders"/>{{ t('我的订单') }}</RouterLink>
            <RouterLink to="/account/credits" :class="{'is-active':route.name==='credit-history'}"><NavIcon name="coins"/>{{ t('积分消费记录') }}</RouterLink>
            <RouterLink v-if="analyticsAllowed" to="/analytics" :aria-current="route.name==='analytics' ? 'page' : undefined"><NavIcon name="dashboard"/>{{ t('数据看板') }}</RouterLink>
          </template>
          <button v-else type="button" class="mobile-login-link" @click="menuOpen=false; menuButton?.focus(); showLoginDialog()"><NavIcon name="account"/>{{ t('登录/注册') }}</button>
        </nav>
        <div v-if="compactHeader" class="consumer-mobile-menu-actions">
          <div v-if="!isHome" class="consumer-menu-language"><span>{{ t('界面语言') }}</span><LanguageSwitcher/></div>
          <RewardsMenu inline/>
        </div>
        <RouterLink class="consumer-menu-create" to="/create">{{ t('去制作一首歌') }} <NavIcon name="arrow"/></RouterLink>
      </section>
    </template>
    <div class="music-shell-body">
      <main id="main-content" :class="{workspace:!isHome && !isDiscover && !isMusicEvent, 'photo-workspace':isPhotoStudio}" tabindex="-1"><slot/></main>
      <SiteFooter v-if="!isAgent && !isDiscoverSong"/>
    </div>
    <GlobalPlayer v-if="!isAgent" :show-subtitle="isDiscoverSong || isMusicEvent"/>
  </div>
</template>

<style scoped>
/* Keep the account controls steady when switching languages. */
.navigation-label { display:inline-grid; white-space:nowrap; }
.navigation-label::before, .navigation-label::after, .navigation-label > span { grid-area:1 / 1; }
.navigation-label::before { content:attr(data-zh); visibility:hidden; }
.navigation-label::after { content:attr(data-en); visibility:hidden; }
.site-navigation-header { background:#fffaf8ed; border-bottom:1px solid var(--line); }
.site-navigation-header .consumer-header-actions { flex:none; gap:clamp(7px, .8vw, 12px); }
.site-navigation-header .consumer-navigation > a { position:relative; color:var(--ink); font-size:15px; }
.site-navigation-header .consumer-navigation > a.is-active,
.site-navigation-header .consumer-header-actions > a.is-active,
.site-nav-more-button.is-active { color:var(--accent-text); }
.site-navigation-header .consumer-navigation > a.is-active::after,
.site-navigation-header .consumer-header-actions > a.is-active::after {
  position:absolute; content:""; inset-inline:50% auto; bottom:-6px;
  width:24px; height:2px; transform:translateX(-50%); border-radius:2px; background:var(--accent);
}
.site-navigation-header .consumer-header-actions > a.is-active { position:relative; }
.site-navigation-header :deep(.language-switch) { flex:none; }
.site-navigation-header :deep(.language-switch button),
.site-navigation-header :deep(.language-switch a) { min-inline-size:24px; text-align:center; }
@media(min-width:1201px) {
  .site-navigation-header .consumer-brand :deep(.brand-logo) { --brand-icon-size:48px; }
  .site-navigation-header :deep(.account-trigger) { inline-size:154px; justify-content:space-between; }
  .site-navigation-header :deep(.account-trigger-name) { min-inline-size:0; }
  .site-navigation-header :deep(.account-login) { inline-size:140px; padding-inline:8px; }
}
@media(max-width:1200px) {
  .site-navigation-header .consumer-header-inner { width:calc(100% - 32px); }
}
@media(max-width:360px) {
  .site-navigation-header .mobile-menu-toggle .navigation-label { display:none; }
}
.consumer-discover-link { color: var(--accent-text); font-size: .85rem; white-space: nowrap; }
.music-event-shell, .music-event-shell .music-shell-body { background:#fff; }
.music-event-shell :deep(.q-player) { left:0; right:0; bottom:0; transform:none; width:100%; border:0; border-top:1px solid #eadede; border-radius:0; background:#fff9f8; color:#202027; padding:10px max(16px,calc((100vw - 1260px)/2)); }
.music-event-shell :deep(.q-player-toggle) { background:#c91f27; color:#fff; }
.music-event-shell :deep(.q-player input) { accent-color:#c91f27; }
.music-event-shell :deep(.q-player > .q-player-lyric:empty) { display:none; }
@media (max-width:650px) {
  .music-event-shell :deep(.q-player) { gap:5px 8px; padding:8px 12px max(8px,env(safe-area-inset-bottom)); }
  .music-event-shell :deep(.q-player .q-player-volume) { display:none; }
  .music-event-shell :deep(.q-player .q-player-info) { flex:1; max-width:none; }
}
@media(min-width:1201px) {
  .site-navigation-header .consumer-header-inner {
    width:calc(100% - 32px);
    max-width:1640px;
    column-gap:clamp(12px, 1.4vw, 24px);
  }
  .site-navigation-header .consumer-navigation {
    position:relative;
    flex:1;
    min-width:0;
    justify-content:center;
    gap:24px;
  }
  .site-navigation-header .consumer-navigation > a { flex:none; white-space:nowrap; }
  .site-navigation-header .consumer-navigation > .site-nav-hidden {
    position:absolute;
    inset-inline-end:0;
    visibility:hidden;
    pointer-events:none;
  }
}
.site-nav-more { position:relative; flex:none; }
.site-nav-more-button {
  display:inline-flex;
  align-items:center;
  gap:8px;
  min-height:36px;
  padding:0 12px;
  border:1px solid var(--line);
  border-radius:20px;
  color:var(--ink);
  white-space:nowrap;
  font-size:14px;
}
.site-nav-more-button:hover, .site-nav-more-button[aria-expanded="true"] { background:var(--accent-soft); }
.site-nav-chevron {
  width:6px;
  height:6px;
  border:solid currentColor;
  border-width:0 1px 1px 0;
  transform:translateY(-2px) rotate(45deg);
}
.site-nav-menu {
  position:absolute;
  top:calc(100% + 8px);
  inset-inline-end:0;
  min-width:180px;
  padding:6px;
  border:1px solid var(--line);
  border-radius:12px;
  background:#fffaf8;
  box-shadow:0 12px 28px #44221119;
}
.site-nav-menu a { display:block; padding:9px 12px; border-radius:7px; font-size:14px; }
.site-nav-menu a:hover, .site-nav-menu a.is-active { background:var(--accent-soft); }

@media(max-width:1200px) {
  .site-navigation-header .mobile-menu-toggle {
    display:inline-flex;
    align-items:center;
    gap:5px;
    width:auto;
    padding-inline:9px;
    border-radius:20px;
    flex:none;
    white-space:nowrap;
    font-size:12px;
  }
}
@media(max-width:480px) {
  .site-navigation-header .consumer-header-inner,
  .site-navigation-header .consumer-header-actions { gap:5px; }
  .site-navigation-header .consumer-header-actions :deep(.account-login) { width:38px; padding:0; }
  .site-navigation-header .consumer-header-actions :deep(.account-login-icon) { display:block; width:17px; height:17px; }
  .site-navigation-header .consumer-header-actions :deep(.account-login-label) { display:none; }
}
.consumer-shell .workspace.photo-workspace { max-width:none; padding:0; }
.consumer-shell.account-shell { background: #fff; }
.consumer-shell.orders-shell { background: #f5f3ef; }
.consumer-shell:is(.account-shell, .orders-shell) .consumer-header { background: #fff; }
.consumer-shell.account-shell .workspace { max-width: 1280px; }
.consumer-shell.orders-shell .workspace { max-width: 1320px; }
.consumer-shell.recharge-shell { background: #fff4f5; }
.consumer-shell.recharge-shell .workspace { max-width: 1420px; padding: 0 28px 40px; }
@media (max-width: 600px) { .consumer-shell.recharge-shell .workspace { padding: 0 12px 24px; } }
.discover-shell :deep(.q-player) { left:0; right:0; bottom:0; transform:none; width:100%; border:0; border-top:1px solid #e8e8ed; border-radius:0; padding:12px max(24px, calc((100vw - 1600px) / 2)); gap:16px; background:#fffffff7; color:#252529; box-shadow:0 -4px 20px #00000005; }
.discover-shell :deep(.q-player-info) { flex:initial; width:210px; max-width:210px; }
.discover-shell :deep(.q-player-info > strong) { font-weight:600; }
.discover-shell :deep(.q-player-info > span) { color:#767680; }
.discover-shell :deep(.q-player-toggle) { border:0; background:#ff4438; color:#fff; }
.discover-song-shell :deep(.q-player-toggle) { background:#202020; }
.discover-song-shell, .discover-song-shell .music-shell-body { background:#fcfcfc; }
.discover-mobile-navigation, .discover-mobile-menu-actions { display: none; }
@media (max-width:760px) {
  .discover-mobile-header { --site-header-height: 60px; background: #fff; border-color: #e9ece8; }
  .discover-mobile-header .consumer-header-inner { gap: 8px; }
  .discover-mobile-header .consumer-brand :deep(.brand-logo) { --brand-lockup-width: min(112px, 30vw); }
  .discover-mobile-navigation { display: flex; align-items: center; gap: clamp(9px, 3vw, 20px); margin-inline-start: auto; }
  .discover-mobile-navigation a { height: 59px; display: flex; align-items: center; white-space: nowrap; font-size: 14px; }
  .discover-mobile-navigation a[aria-current='page'] { color: #c63b2a; border-bottom: 2px solid #c63b2a; font-weight: 700; }
  .discover-shell:not(:has(#discover-playlists)) .discover-mobile-playlists { display: none; }
  .discover-mobile-header .consumer-header-actions > :not(.mobile-menu-toggle):not(.mobile-credit-entry):not(.user-account) { display: none; }
  .discover-mobile-header .consumer-header-actions .mobile-menu-toggle {
    width: 34px;
    min-height: 42px;
    padding: 0;
    border: 0;
    justify-content: center;
  }
  .discover-mobile-header .mobile-menu-toggle .navigation-label { display: none; }
  .discover-mobile-menu-actions { display: flex; align-items: center; justify-content: space-between; margin: 8px 14px; }
}
@media (max-width:700px) {
  .discover-shell :deep(.q-player) { gap:10px; padding:10px 16px; }
  .discover-shell :deep(.q-player-info) { flex:1; width:auto; max-width:none; }
  .discover-song-shell :deep(.q-player) { min-height:0; gap:5px 10px; padding:8px 16px; }
  .discover-song-shell :deep(.q-player .q-player-volume) { display:none; }
  .discover-song-shell :deep(.q-player-navigation) { order:2; }
}
</style>

<style scoped>
.consumer-menu-wallet { display:flex; align-items:center; justify-content:space-between; gap:12px; padding:14px; margin-bottom:12px; border:1px solid #f1c6b8; border-radius:14px; background:#fff3ec; color:#c53d26; }
.consumer-menu-wallet > span:first-child { display:grid; gap:4px; min-width:0; }
.consumer-menu-wallet strong { color:#382c30; font-size:15px; }
.consumer-menu-wallet small { color:#7d6669; font-size:12px; overflow-wrap:anywhere; }
.consumer-menu-wallet > span:last-child { flex:none; font-size:14px; font-weight:700; }
.consumer-mobile-menu-actions { display:grid; gap:12px; margin:16px 0; padding:14px; border-block:1px solid var(--line); }
.consumer-menu-language { display:flex; align-items:center; justify-content:space-between; gap:12px; color:var(--ink); font-size:14px; }
@media(max-width:760px) {
  .site-navigation-header { --site-header-height:64px; }
  .site-navigation-header .consumer-header-inner { width:calc(100% - 32px); gap:4px; }
  .site-navigation-header .consumer-brand { flex:0 1 132px; min-width:0; }
  .site-navigation-header .consumer-brand :deep(.brand-logo) { width:100%; max-width:min(31vw,132px); }
  .site-navigation-header .consumer-brand :deep(.brand-logo > img) { width:100%; }
  .site-navigation-header .consumer-header-actions { gap:4px; margin-inline-start:auto; }
  .site-navigation-header .consumer-my-music,.site-navigation-header .consumer-recharge,.site-navigation-header .consumer-credits { display:none; }
  .site-navigation-header .mobile-menu-toggle { box-sizing:border-box; width:44px; height:44px; min-height:44px; padding:0; justify-content:center; border:1px solid var(--line); border-radius:50%; }
  .site-navigation-header .mobile-menu-toggle .navigation-label { display:none; }
  .site-navigation-header .consumer-header-actions :deep(.account-trigger),.site-navigation-header .consumer-header-actions :deep(.account-login) { box-sizing:border-box; width:44px; min-width:44px; min-height:44px; height:44px; padding:0; border:0; background:transparent; justify-content:center; }
  .site-navigation-header .consumer-header-actions :deep(.account-trigger-name),.site-navigation-header .consumer-header-actions :deep(.account-chevron),.site-navigation-header .consumer-header-actions :deep(.account-login-label) { display:none; }
  .site-navigation-header .consumer-header-actions :deep(.account-trigger-avatar) { width:32px; height:32px; }
  .site-navigation-header .consumer-header-actions :deep(.account-login-icon) { display:block; width:22px; height:22px; color:var(--accent-text); }
  .home-light-shell .consumer-header-actions :deep(.language-switch button) { min-inline-size:44px; min-block-size:44px; }
  .discover-mobile-header .discover-mobile-navigation { width:calc(100% - 32px); height:40px; margin:0 auto; gap:24px; justify-content:flex-start; }
  .discover-mobile-header .discover-mobile-navigation a { height:39px; }
  .discover-mobile-header + .navigation-backdrop + .consumer-mobile-menu { top:112px; }
}
@media(max-width:480px) {
  .home-light-shell .consumer-header-actions :deep(.language-switch > span),
  .home-light-shell .consumer-header-actions :deep(.language-switch button.selected) { display:none; }
  .home-light-shell .consumer-header-actions :deep(.language-switch button) { border:1px solid var(--line); }
  .home-light-shell .consumer-header-actions :deep(.mobile-credit-entry) { min-width:44px; }
}
@media(max-width:360px) {
  .site-navigation-header .consumer-header-inner { width:calc(100% - 24px); }
  .site-navigation-header .consumer-brand :deep(.brand-logo) { max-width:84px; }
  .home-light-shell .consumer-brand :deep(.brand-logo) { width:min(100%, var(--brand-icon-size)); }
  .home-light-shell .consumer-brand :deep(.brand-logo > img) { width:var(--brand-icon-only-width); }
  .home-light-shell .consumer-header-actions :deep(.mobile-credit-entry) { gap:4px; padding-inline:4px; }
}
</style>

<style scoped>
.consumer-recharge { color:#ee5741; font-size:13px; font-weight:700; text-decoration:none; white-space:nowrap; }
.consumer-credits { display:inline-flex; align-items:center; gap:5px; padding:5px 11px; border:1px solid #f4d9cd; border-radius:18px; background:#fff7f3; color:#c0472c; font-size:12px; font-weight:600; text-decoration:none; white-space:nowrap; }
.consumer-credits svg { width:13px; height:13px; fill:currentColor; }
.consumer-credits strong { font-size:13px; font-variant-numeric:tabular-nums; }
.consumer-credits:hover { background:#ffede4; border-color:#f3ad92; }
.consumer-menu-credits { margin:14px 0 0; text-align:center; font-size:13px; font-weight:700; color:#c0472c; }
.consumer-login { border:0; cursor:pointer; font-family:inherit; }
.mobile-login-link { display:flex; align-items:center; gap:12px; width:100%; padding:13px 14px; border-radius:10px; color:#665259; font-size:14px; text-align:left; }
.mobile-login-link:hover { background:var(--accent-soft); color:var(--accent-text); }
.mobile-login-link svg { width:18px; height:18px; }
@media(max-width:600px) {
  .consumer-header-actions { gap:8px; }
  /* The recharge entry remains available in the mobile menu. */
  .consumer-recharge { display:none; }
  /* 窄屏顶栏空间有限，余额在展开的移动菜单里显示。 */
  .consumer-credits { display:none; }
}
@media(max-width:380px) {
  .consumer-shell .consumer-header-actions { gap:4px; }
  .consumer-header-inner { gap:6px; }
  .consumer-brand :deep(.brand-logo) { --brand-gap:6px; --brand-icon-size:30px; }
  .consumer-brand :deep(.brand-logo-type strong) { font-size:13px; }
}
</style>
