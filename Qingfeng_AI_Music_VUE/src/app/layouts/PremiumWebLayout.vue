<script setup lang="ts">
import { t, locale, discoverHref } from '../../shared/i18n/index'
import { english } from '../../shared/i18n/en'
import { readInviteStatus } from '../../modules/beta-access/api'
import { homePaths } from '../../shared/i18n/home-seo'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import GlobalPlayer from '../../shared/player/GlobalPlayer.vue'
import { usePlayer } from '../../shared/player/store'
import BrandLogo from '../../shared/ui/BrandLogo.vue'
import SiteFooter from './SiteFooter.vue'
import NavIcon from '../../shared/ui/NavIcon.vue'
import LanguageSwitcher from '../../shared/i18n/LanguageSwitcher.vue'
import RewardsMenu from '../../shared/ui/RewardsMenu.vue'
import UserAccountMenu from '../../shared/ui/UserAccountMenu.vue'
import { accountState, ensureAccountState, refreshAccountState } from '../../shared/identity/account-state'
import { logtoState, refreshLogtoState } from '../../shared/identity/logto-state'
import { creditBalance, refreshCreditBalance } from '../../shared/identity/credit-balance'
import { showLoginDialog } from '../../shared/identity/login-dialog'
import { distributionPublicEntry } from '../../modules/distribution/api'

const route = useRoute(), player = usePlayer()
const screen = window.matchMedia('(max-width: 1200px)')
const mobile = ref(screen.matches), menuOpen = ref(false)
const menuButton = ref<HTMLButtonElement>(), menu = ref<HTMLElement>()
const desktopNavigation = ref<HTMLElement>(), moreButton = ref<HTMLButtonElement>()
const visibleNavigationCount = ref(Infinity), moreOpen = ref(false)
const isDiscoverSong = computed(() => route.name === 'discover-song')
const isMusicEvent = computed(() => route.name === 'music-event')
const publicListening = computed(() => route.name === 'gift' || route.name === 'artist-home' || route.name === 'discover' || isDiscoverSong.value || isMusicEvent.value)
const isHome = computed(() => route.name === 'home')
const homePath = computed(() => homePaths[locale.value])
const isAgent = computed(() => route.name === 'agent')
const isDiscover = computed(() => route.name === 'discover' || isDiscoverSong.value)
const hasFullNavigation = computed(() => !publicListening.value || route.name === 'discover')
const isPhotoStudio = computed(() => route.name === 'photo-studio')
const authenticated = computed(() => accountState.value.authenticated || logtoState.value.authenticated)
const navigation = computed(() => [
  { to: '/', label: '首页', icon: 'home', agent: false },
  { to: '/create', label: '开始创作', icon: 'home', agent: false },
  { to: '/agent', label: '智能助手', icon: 'agent', agent: true },
  { to: '/#inspiration', label: '推荐', icon: 'music', agent: false },
  { to: discoverHref.value, label: '广场', icon: 'music', agent: false },
  ...(distributionPublicEntry ? [{ to: '/distribution', label: '全球发行', icon: 'music', agent: false }] : []),
  { to: '/#how', label: '如何制作', icon: 'guide', agent: false },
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
  if (route.name === 'discover') {
    // Public Discover also accepts visitors who have signed in without an invite.
    const access = await readInviteStatus().catch(() => undefined)
    if (!access?.admitted || route.name !== 'discover' || !authenticated.value) return
  }
  await refreshCreditBalance(true)
}
watch([authenticated, hasFullNavigation, () => route.name === 'discover'], () => { void refreshHeaderCredits() }, { immediate: true })
function refreshAccount() {
  if (!hasFullNavigation.value) return
  void Promise.all([
    refreshAccountState().catch(() => undefined),
    refreshLogtoState().catch(() => undefined),
  ]).then(refreshHeaderCredits)
}
function visibleAccount() { if (document.visibilityState === 'visible') refreshAccount() }
onMounted(() => {
  screen.addEventListener('change', resize); document.addEventListener('keydown', onKey)
  document.addEventListener('pointerdown', dismissMore)
  // The account page owns its initial read after ensuring the creator session.
  if (route.name !== 'identity' && hasFullNavigation.value) { void ensureAccountState().catch(() => undefined); void refreshLogtoState().catch(() => undefined) }
  window.addEventListener('qingfeng:identity-changed', refreshAccount)
  document.addEventListener('visibilitychange', visibleAccount)
})
onBeforeUnmount(() => {
  screen.removeEventListener('change', resize); document.removeEventListener('keydown', onKey)
  document.removeEventListener('pointerdown', dismissMore)
  window.removeEventListener('qingfeng:identity-changed', refreshAccount)
  document.removeEventListener('visibilitychange', visibleAccount)
  document.body.classList.remove('navigation-open', 'has-preview')
})
</script>
<template>
  <div class="music-shell consumer-shell" :class="{'gift-shell':publicListening && !hasFullNavigation, 'home-light-shell':isHome, 'agent-shell':isAgent, 'discover-shell':isDiscover, 'discover-song-shell':isDiscoverSong, 'music-event-shell':isMusicEvent}">
    <a class="skip-link" href="#main-content">{{ t('跳到主要内容') }}</a>
    <header v-if="!isDiscoverSong && !isMusicEvent" class="consumer-header" :class="{ 'site-navigation-header':hasFullNavigation }">
      <div class="consumer-header-inner">
        <RouterLink class="consumer-brand" :to="homePath" :aria-label="t('Cheerful Music 青风音乐首页')"><BrandLogo :compact="mobile || !hasFullNavigation"/></RouterLink>
        <nav v-if="hasFullNavigation" ref="desktopNavigation" class="consumer-navigation" :class="{'has-nav-overflow':overflowNavigation.length}" :aria-label="t('主导航')">
          <template v-for="(item, index) in navigation" :key="item.to">
            <RouterLink v-if="item.agent" to="/agent" class="agent-nav-link" :class="{'is-active':isActive(item.to), 'site-nav-hidden':index >= visibleNavigationCount}" :aria-current="isActive(item.to)?'page':undefined">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="4" y="8" width="16" height="11" rx="2.5"/><path d="M12 4v4M9 13h.01M15 13h.01M9.5 16h5"/></svg>
              <span class="navigation-label" :data-zh="item.label" :data-en="english[item.label]"><span>{{ t(item.label) }}</span></span><span class="agent-nav-new">New</span>
            </RouterLink>
            <RouterLink v-else :to="navigationTarget(item.to)" :class="{'is-active':isActive(item.to), 'site-nav-hidden':index >= visibleNavigationCount}" :aria-current="isActive(item.to)?'page':undefined">
              <span class="navigation-label" :data-zh="item.label" :data-en="english[item.label]"><span>{{ t(item.label) }}</span></span>
            </RouterLink>
          </template>
          <div class="site-nav-more" :class="{'site-nav-hidden':!overflowNavigation.length}">
            <button ref="moreButton" type="button" class="site-nav-more-button" :class="{ 'is-active':overflowNavigation.some(item => isActive(item.to)) }" :aria-expanded="moreOpen" aria-controls="site-nav-overflow" @click="moreOpen=!moreOpen"><span class="navigation-label" data-zh="更多" data-en="More"><span>{{ t('更多') }}</span></span><span class="site-nav-chevron" aria-hidden="true"/></button>
            <div v-show="moreOpen" id="site-nav-overflow" class="site-nav-menu">
              <RouterLink v-for="item in overflowNavigation" :key="item.to" :to="navigationTarget(item.to)"
                :class="{'is-active':isActive(item.to)}" :aria-current="isActive(item.to)?'page':undefined" @click="moreOpen=false">{{ t(item.label) }}</RouterLink>
            </div>
          </div>
        </nav>
        <div class="consumer-header-actions">
          <RouterLink v-if="route.name === 'artist-home'" class="consumer-discover-link" :to="discoverHref">{{ t('广场') }}</RouterLink>
          <LanguageSwitcher/>
          <RouterLink v-if="hasFullNavigation" class="consumer-my-music" :class="{'is-active':route.path.startsWith('/works')}" to="/works" :aria-current="route.path.startsWith('/works') ? 'page' : undefined"><NavIcon name="music"/><span class="navigation-label" data-zh="我的音乐" :data-en="english['我的音乐']"><span>{{ t('我的音乐') }}</span></span></RouterLink>
          <RouterLink v-if="hasFullNavigation" class="consumer-recharge" :class="{'is-active':isActive('/recharge')}" :aria-current="isActive('/recharge') ? 'page' : undefined" to="/recharge"><span class="navigation-label" data-zh="充值" data-en="Credits"><span>{{ locale === 'en' ? 'Credits' : '充值' }}</span></span></RouterLink>
          <RewardsMenu v-if="hasFullNavigation"/>
          <UserAccountMenu v-if="hasFullNavigation" :navigation-open="menuOpen" @opened="menuOpen=false" />
          <RouterLink v-if="hasFullNavigation && authenticated && creditBalance !== null" class="consumer-credits" to="/recharge" :aria-label="`${t('可用积分')} ${creditBalance}`">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3 14.2 8.8 20 11l-5.8 2.2L12 19l-2.2-5.8L4 11l5.8-2.2L12 3Z"/></svg>
            <strong>{{ creditBalance }}</strong><span class="navigation-label" data-zh="积分" :data-en="english['积分']"><span>{{ t('积分') }}</span></span>
          </RouterLink>
          <button v-if="hasFullNavigation" ref="menuButton" class="mobile-menu-toggle" :aria-expanded="menuOpen" aria-controls="consumer-navigation" :aria-label="menuOpen?t('关闭导航'):t('更多')" @click="menuOpen=!menuOpen"><NavIcon name="menu"/><span class="navigation-label" data-zh="更多" data-en="More"><span>{{ t('更多') }}</span></span></button>
        </div>
      </div>
    </header>
    <template v-if="menuOpen && hasFullNavigation">
      <button class="navigation-backdrop" :aria-label="t('关闭导航')" @click="closeMenu"></button>
      <section id="consumer-navigation" ref="menu" class="consumer-mobile-menu" role="dialog" :aria-label="t('音乐网站导航')" aria-modal="true">
        <div class="consumer-menu-heading"><strong>{{ t('想从哪里开始？') }}</strong><button class="consumer-menu-close" :aria-label="t('关闭导航')" @click="closeMenu"><NavIcon name="close"/></button></div>
        <nav :aria-label="t('手机导航')"><RouterLink v-for="item in navigation" :key="item.to" :to="navigationTarget(item.to)" :class="{'is-active':isActive(item.to), 'agent-menu-link':item.agent}" :aria-current="isActive(item.to)?'page':undefined"><NavIcon :name="item.icon"/>{{ t(item.label) }}<span v-if="item.agent" class="agent-nav-new">New</span></RouterLink><RouterLink to="/works" :aria-current="route.path.startsWith('/works') ? 'page' : undefined"><NavIcon name="music"/>{{ t('我的音乐') }}</RouterLink><RouterLink v-if="accountState.authenticated || logtoState.authenticated" to="/account" :class="{'is-active':route.name==='identity'}"><NavIcon name="account"/>{{ t('账号与登录') }}</RouterLink><button v-else type="button" class="mobile-login-link" @click="menuOpen=false; showLoginDialog()"><NavIcon name="account"/>{{ t('登录/注册') }}</button></nav>
        <RouterLink class="consumer-menu-create" to="/create">{{ t('去制作一首歌') }} <NavIcon name="arrow"/></RouterLink>
        <p v-if="creditBalance !== null" class="consumer-menu-credits">{{ t('可用积分') }}：{{ creditBalance }}</p>
        <RouterLink class="consumer-recovery-link" to="/recharge" :aria-current="isActive('/recharge') ? 'page' : undefined">{{ locale === 'en' ? 'Recharge credits' : '充值创作积分' }}</RouterLink>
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
/* Keep both translations in the same grid cell so changing languages cannot move the next control. */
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
    gap:clamp(18px, 1.5vw, 28px);
  }
  .site-navigation-header .consumer-navigation.has-nav-overflow { justify-content:flex-start; }
  .site-navigation-header .consumer-navigation > a { flex:none; white-space:nowrap; }
  .site-navigation-header .consumer-navigation > .site-nav-hidden {
    position:absolute;
    inset-inline-end:0;
    visibility:hidden;
    pointer-events:none;
  }
}
.site-nav-more { position:relative; flex:none; margin-inline-start:auto; }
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
.discover-shell :deep(.q-player) { left:0; right:0; bottom:0; transform:none; width:100%; border:0; border-top:1px solid #e8e8ed; border-radius:0; padding:12px max(24px, calc((100vw - 1600px) / 2)); gap:16px; background:#fffffff7; color:#252529; box-shadow:0 -4px 20px #00000005; }
.discover-shell :deep(.q-player-info) { flex:initial; width:210px; max-width:210px; }
.discover-shell :deep(.q-player-info > strong) { font-weight:600; }
.discover-shell :deep(.q-player-info > span) { color:#767680; }
.discover-shell :deep(.q-player-toggle) { border:0; background:#ff4438; color:#fff; }
.discover-song-shell :deep(.q-player-toggle) { background:#202020; }
.discover-song-shell, .discover-song-shell .music-shell-body { background:#fcfcfc; }
@media (max-width:700px) {
  .discover-shell :deep(.q-player) { gap:10px; padding:10px 16px; }
  .discover-shell :deep(.q-player-info) { flex:1; width:auto; max-width:none; }
  .discover-song-shell :deep(.q-player) { min-height:0; gap:5px 10px; padding:8px 16px; }
  .discover-song-shell :deep(.q-player > .q-player-lyric),
  .discover-song-shell :deep(.q-player .q-player-volume) { display:none; }
  .discover-song-shell :deep(.q-player-navigation) { order:2; }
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
