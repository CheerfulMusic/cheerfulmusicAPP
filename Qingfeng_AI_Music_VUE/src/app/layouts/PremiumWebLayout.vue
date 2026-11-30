<script setup lang="ts">
import { t, locale, discoverHref } from '../../shared/i18n/index'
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
import { newYorkSummit } from '../../modules/music-events/event'

const route = useRoute(), player = usePlayer()
const screen = window.matchMedia('(max-width: 1200px)')
const mobile = ref(screen.matches), menuOpen = ref(false)
const menuButton = ref<HTMLButtonElement>(), menu = ref<HTMLElement>()
const isDiscoverSong = computed(() => route.name === 'discover-song')
const isMusicEvent = computed(() => route.name === 'music-event')
const publicListening = computed(() => route.name === 'gift' || route.name === 'artist-home' || route.name === 'discover' || isDiscoverSong.value || isMusicEvent.value)
const isHome = computed(() => route.name === 'home')
const homePath = computed(() => homePaths[locale.value])
const isAgent = computed(() => route.name === 'agent')
const isDiscover = computed(() => route.name === 'discover' || isDiscoverSong.value)
const isPhotoStudio = computed(() => route.name === 'photo-studio')
const authenticated = computed(() => accountState.value.authenticated || logtoState.value.authenticated)
const navigation = computed(() => [
  { to: '/', label: '首页', icon: 'home', agent: false },
  { to: '/create', label: '开始创作', icon: 'home', agent: false },
  { to: '/agent', label: '智能助手', icon: 'agent', agent: true },
  { to: '/#inspiration', label: '推荐', icon: 'music', agent: false },
  { to: discoverHref.value, label: '广场', icon: 'music', agent: false },
  ...(isHome.value ? [{ to: newYorkSummit.path, label: newYorkSummit.copy[locale.value].name, icon: 'music', agent: false }] : []),
  ...(distributionPublicEntry ? [{ to: '/distribution', label: '全球发行', icon: 'music', agent: false }] : []),
  { to: '/#how', label: '如何制作', icon: 'guide', agent: false },
])
const isActive = (to: string) => {
  if (to.startsWith('/#')) return route.name === 'home' && route.hash === to.slice(1)
  if (to === '/') return isHome.value && !route.hash
  if (to === '/distribution') return route.path === to || route.path.startsWith(to + '/')
  return (to === '/create' && isPhotoStudio.value) || (route.path === to && !route.hash)
}
const navigationTarget = (to: string) =>
  to === '/' || to.startsWith('/#') ? homePath.value + to.slice(1) : to
function resize() { mobile.value = screen.matches; if (!mobile.value) menuOpen.value = false }
async function closeMenu() { menuOpen.value = false; await nextTick(); menuButton.value?.focus() }
function onKey(event: KeyboardEvent) {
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
watch(() => route.fullPath, () => { menuOpen.value = false })
watch(() => !!player.current, value => document.body.classList.toggle('has-preview', value), { immediate: true })
// 峰会页不显示余额。等签到后进入创作页再读，避免登录成功但签到尚未完成时触发内测门禁。
watch([authenticated, isMusicEvent], ([value, event]) => {
  if (!event) void refreshCreditBalance(value)
}, { immediate: true })
function refreshAccount() {
  if (publicListening.value) return
  void Promise.all([
    refreshAccountState().catch(() => undefined),
    refreshLogtoState().catch(() => undefined),
  ]).then(() => refreshCreditBalance(authenticated.value))
}
function visibleAccount() { if (document.visibilityState === 'visible') refreshAccount() }
onMounted(() => {
  screen.addEventListener('change', resize); document.addEventListener('keydown', onKey)
  // The account page owns its initial read after ensuring the creator session.
  if (route.name !== 'identity' && !publicListening.value) { void ensureAccountState().catch(() => undefined); void refreshLogtoState().catch(() => undefined) }
  window.addEventListener('qingfeng:identity-changed', refreshAccount)
  document.addEventListener('visibilitychange', visibleAccount)
})
onBeforeUnmount(() => {
  screen.removeEventListener('change', resize); document.removeEventListener('keydown', onKey)
  window.removeEventListener('qingfeng:identity-changed', refreshAccount)
  document.removeEventListener('visibilitychange', visibleAccount)
  document.body.classList.remove('navigation-open', 'has-preview')
})
</script>
<template>
  <div class="music-shell consumer-shell" :class="{'gift-shell':publicListening, 'home-light-shell':isHome, 'signed-in-home':isHome && authenticated, 'agent-shell':isAgent, 'discover-shell':isDiscover, 'discover-song-shell':isDiscoverSong, 'music-event-shell':isMusicEvent}">
    <a class="skip-link" href="#main-content">{{ t('跳到主要内容') }}</a>
    <header v-if="!isDiscover && !isMusicEvent" class="consumer-header">
      <div class="consumer-header-inner">
        <RouterLink class="consumer-brand" :to="homePath" :aria-label="t('Cheerful Music 青风音乐首页')"><BrandLogo :compact="mobile || publicListening"/></RouterLink>
        <nav v-if="!publicListening" class="consumer-navigation" :aria-label="t('主导航')">
          <template v-for="item in navigation" :key="item.to">
            <RouterLink v-if="item.agent" to="/agent" class="agent-nav-link" :class="{'is-active':isActive(item.to)}" :aria-current="isActive(item.to)?'page':undefined">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="4" y="8" width="16" height="11" rx="2.5"/><path d="M12 4v4M9 13h.01M15 13h.01M9.5 16h5"/></svg>
              <span>{{ t(item.label) }}</span><span class="agent-nav-new">New</span>
            </RouterLink>
            <RouterLink v-else :to="navigationTarget(item.to)" :class="{'is-active':isActive(item.to), 'summit-nav-link':item.to === newYorkSummit.path}" :aria-current="isActive(item.to)?'page':undefined">{{ t(item.label) }}</RouterLink>
          </template>
        </nav>
        <div class="consumer-header-actions">
          <RouterLink v-if="route.name === 'artist-home'" class="consumer-discover-link" :to="discoverHref">{{ t('广场') }}</RouterLink>
          <LanguageSwitcher/>
          <RouterLink v-if="!publicListening" class="consumer-my-music" :class="{'is-active':route.path.startsWith('/works')}" to="/works"><NavIcon name="music"/><span>{{ t('我的音乐') }}</span></RouterLink>
          <RouterLink v-if="!publicListening" class="consumer-recharge" to="/recharge">{{ locale === 'en' ? 'Credits' : '充值' }}</RouterLink>
          <RewardsMenu v-if="!publicListening"/>
          <UserAccountMenu v-if="!publicListening" :navigation-open="menuOpen" @opened="menuOpen=false" />
          <RouterLink v-if="!publicListening && creditBalance !== null" class="consumer-credits" to="/recharge" :aria-label="`${t('可用积分')} ${creditBalance}`">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3 14.2 8.8 20 11l-5.8 2.2L12 19l-2.2-5.8L4 11l5.8-2.2L12 3Z"/></svg>
            <strong>{{ creditBalance }}</strong><span>{{ t('积分') }}</span>
          </RouterLink>
          <button v-if="!publicListening" ref="menuButton" class="mobile-menu-toggle" :aria-expanded="menuOpen" aria-controls="consumer-navigation" :aria-label="menuOpen?t('关闭导航'):t('打开导航')" @click="menuOpen=!menuOpen"><NavIcon name="menu"/></button>
        </div>
      </div>
    </header>
    <template v-if="menuOpen && !publicListening">
      <button class="navigation-backdrop" :aria-label="t('关闭导航')" @click="closeMenu"></button>
      <section id="consumer-navigation" ref="menu" class="consumer-mobile-menu" role="dialog" :aria-label="t('音乐网站导航')" aria-modal="true">
        <div class="consumer-menu-heading"><strong>{{ t('想从哪里开始？') }}</strong><button class="consumer-menu-close" :aria-label="t('关闭导航')" @click="closeMenu"><NavIcon name="close"/></button></div>
        <nav :aria-label="t('手机导航')"><RouterLink v-for="item in navigation" :key="item.to" :to="navigationTarget(item.to)" :class="{'is-active':isActive(item.to), 'agent-menu-link':item.agent}"><NavIcon :name="item.icon"/>{{ t(item.label) }}<span v-if="item.agent" class="agent-nav-new">New</span></RouterLink><RouterLink to="/works"><NavIcon name="music"/>{{ t('我的音乐') }}</RouterLink><RouterLink v-if="accountState.authenticated || logtoState.authenticated" to="/account" :class="{'is-active':route.name==='identity'}"><NavIcon name="account"/>{{ t('账号与登录') }}</RouterLink><button v-else type="button" class="mobile-login-link" @click="menuOpen=false; showLoginDialog()"><NavIcon name="account"/>{{ t('登录/注册') }}</button></nav>
        <RouterLink class="consumer-menu-create" to="/create">{{ t('去制作一首歌') }} <NavIcon name="arrow"/></RouterLink>
        <p v-if="creditBalance !== null" class="consumer-menu-credits">{{ t('可用积分') }}：{{ creditBalance }}</p>
        <RouterLink class="consumer-recovery-link" to="/recharge">{{ locale === 'en' ? 'Recharge credits' : '充值创作积分' }}</RouterLink>
        <RouterLink class="consumer-recovery-link" to="/account">{{ t('找回之前的音乐') }}</RouterLink>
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
.consumer-discover-link { color: var(--accent-text); font-size: .85rem; white-space: nowrap; }
.home-light-shell .consumer-navigation .summit-nav-link { position:relative; color:var(--accent-text); font-weight:700; }
.summit-nav-link::after { content:''; position:absolute; bottom:1px; left:50%; width:26px; height:2px; border-radius:4px; background:#ed9c8e; transform:translateX(-50%); }
.summit-nav-link:hover::after { background:var(--accent); }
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
  .home-light-shell .consumer-header-inner {
    display:var(--home-header-layout, flex);
    width:calc(100% - 32px);
    gap:0 12px;
    grid-template-columns:auto minmax(0,1fr) auto;
    grid-template-rows:calc(var(--home-header-height) - 50px) 50px;
  }
  .signed-in-home .consumer-header-inner { max-width:1400px; }
  .home-light-shell .consumer-brand { grid-column:1; }
  .home-light-shell .consumer-header-actions { grid-column:3; justify-self:end; flex-shrink:0; gap:10px; }
  .home-light-shell .consumer-navigation {
    grid-column:1 / -1;
    grid-row:2;
    justify-content:center;
    gap:clamp(9px,calc(2vw - 15px),16px);
  }
}
@media(min-width:1440px) {
  .home-light-shell .consumer-navigation { min-width:0; gap:8px; }
  .home-light-shell .consumer-navigation a { font-size:15px; white-space:normal; text-align:center; line-height:1.3; }
}
@media(min-width:1201px) and (max-width:1439px) {
  .home-light-shell { --home-header-layout:grid; --home-header-height:116px; }
}
@media(max-width:480px) {
  .home-light-shell .consumer-header-inner,
  .home-light-shell .consumer-header-actions { gap:5px; }
  html[lang="en"] .home-light-shell .consumer-header-actions :deep(.account-login) { width:38px; padding:0; }
  html[lang="en"] .home-light-shell .consumer-header-actions :deep(.account-login-icon) { display:block; width:17px; height:17px; }
  html[lang="en"] .home-light-shell .consumer-header-actions :deep(.account-login-label) { display:none; }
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
