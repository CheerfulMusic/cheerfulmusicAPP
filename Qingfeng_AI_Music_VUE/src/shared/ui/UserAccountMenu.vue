<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { t } from '../i18n'
import { accountLoggingOut, accountState, logoutAccount } from '../identity/account-state'
import { logtoState } from '../identity/logto-state'
import { maskedPhoneLabel } from '../identity/phone-label'
import { showLoginDialog } from '../identity/login-dialog'
import NavIcon from './NavIcon.vue'
import { analyticsAccess } from '../../modules/analytics/api/analytics'

const props = defineProps<{ navigationOpen?: boolean }>()
const emit = defineEmits<{ opened: [] }>()
const route = useRoute()
const root = ref<HTMLElement>(), trigger = ref<HTMLButtonElement>(), panel = ref<HTMLElement>()
const open = ref(false), error = ref(''), analyticsAllowed = ref(false)
const contactText = ref<HTMLElement>()
const copyStatus = ref('')
async function refreshAnalyticsAccess() {
  try { analyticsAllowed.value = (await analyticsAccess()).allowed === true }
  catch { analyticsAllowed.value = false }
}
const authenticated = computed(() => accountState.value.authenticated || logtoState.value.authenticated)
const accountPage = computed(() => route.name === 'identity' || route.name === 'account-orders')
const contact = computed(() => logtoState.value.authenticated
  ? logtoState.value.email || maskedPhoneLabel(logtoState.value.phoneMasked)
  : accountState.value.email)
const displayName = computed(() => (logtoState.value.authenticated ? logtoState.value.name?.trim() : accountState.value.name?.trim()) || contact.value?.split('@')[0] || t('我的账号'))
const initials = computed(() => displayName.value.split(/\s+/).slice(0, 2).map(part => Array.from(part)[0]).join('').toLocaleUpperCase())

async function copyContact() {
  if (!contact.value) return
  try {
    await navigator.clipboard.writeText(contact.value)
    copyStatus.value = '已复制账号信息'
  } catch {
    const selection = window.getSelection()
    if (contactText.value && selection) {
      const range = document.createRange()
      range.selectNodeContents(contactText.value)
      selection.removeAllRanges()
      selection.addRange(range)
    }
    copyStatus.value = '自动复制失败，请选中账号文字手动复制。'
  }
}
watch(contact, () => { copyStatus.value = '' })
async function close(returnFocus = false) {
  open.value = false
  if (returnFocus) { await nextTick(); trigger.value?.focus() }
}
async function toggle() {
  if (open.value) { await close(); return }
  error.value = ''; copyStatus.value = ''; open.value = true; emit('opened')
  await nextTick(); panel.value?.querySelector<HTMLElement>('a')?.focus()
}
function outside(event: PointerEvent) { if (!root.value?.contains(event.target as Node)) void close() }
function focusOut(event: FocusEvent) {
  // A pointer press can blur the focused link without focusing its button (Safari).
  // Keep the panel mounted until click; outside presses and window blur close it.
  if (event.relatedTarget instanceof Node && !root.value?.contains(event.relatedTarget)) void close()
}
function windowBlur() { void close() }
function keyboard(event: KeyboardEvent) {
  if (!open.value) return
  if (event.key === 'Escape') { event.preventDefault(); void close(true); return }
  if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return
  const items = Array.from(panel.value?.querySelectorAll<HTMLElement>('a,button:not([disabled])') || [])
  if (!items.length) return
  event.preventDefault()
  const index = items.indexOf(document.activeElement as HTMLElement)
  const next = event.key === 'Home' ? 0 : event.key === 'End' ? items.length - 1 : (index + (event.key === 'ArrowUp' ? -1 : 1) + items.length) % items.length
  items[next]?.focus()
}
async function signOut() {
  error.value = ''
  try { await logoutAccount(); window.location.replace('/account?session=signed-out') }
  catch { error.value = '暂时无法退出登录，请稍后重试。' }
}
watch(() => route.fullPath, () => { void close() })
watch(() => props.navigationOpen, value => { if (value) void close() })
watch(authenticated, value => { if (!value) { analyticsAllowed.value = false; void close() } else void refreshAnalyticsAccess() })
onMounted(() => { document.addEventListener('pointerdown', outside); window.addEventListener('blur', windowBlur); if (authenticated.value) void refreshAnalyticsAccess() })
onBeforeUnmount(() => { document.removeEventListener('pointerdown', outside); window.removeEventListener('blur', windowBlur) })
</script>
<template>
  <div ref="root" class="user-account" @focusout="focusOut" @keydown="keyboard">
    <button v-if="!authenticated" type="button" class="account-login" :class="{ 'is-active': route.name === 'identity' }" :aria-label="t('登录/注册')" @click="showLoginDialog">
      <NavIcon name="account" class="account-login-icon" />
      <span class="account-login-label">{{ t('登录/注册') }}</span>
    </button>
    <template v-else>
      <button ref="trigger" type="button" class="account-trigger" :class="{ 'is-active': accountPage || route.name === 'artist-profile', 'is-account-page': accountPage }" :aria-label="t('账号菜单')" :aria-expanded="open" aria-controls="user-account-panel" @click="toggle" @keydown.down.prevent="!open && toggle()">
        <NavIcon v-if="accountPage" name="account" class="account-trigger-icon" /><span v-else class="account-trigger-avatar" aria-hidden="true">{{ initials }}</span><span class="account-trigger-name">{{ displayName }}</span><svg class="account-chevron" viewBox="0 0 16 16" fill="none" aria-hidden="true"><path d="m4 6 4 4 4-4" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>
      </button>
      <div v-if="open" id="user-account-panel" ref="panel" class="account-popover">
        <div class="account-popover-identity"><strong>{{ displayName }}</strong><div v-if="contact" class="account-contact"><span ref="contactText">{{ contact }}</span><button type="button" class="account-copy" :aria-label="t('复制账号信息')" @click.stop="copyContact">{{ t('复制') }}</button></div><small v-if="copyStatus" role="status" aria-live="polite">{{ t(copyStatus) }}</small><small>{{ t(logtoState.authenticated ? '音乐账号' : 'Google 账号') }}</small></div>
        <nav :aria-label="t('账号菜单')">
          <RouterLink to="/profile"><NavIcon name="account" />{{ t('我的资料') }}</RouterLink>
          <RouterLink to="/account"><NavIcon name="account-settings" />{{ t('账号管理') }}</RouterLink>
          <RouterLink to="/account/orders"><NavIcon name="orders" />{{ t('我的订单') }}</RouterLink>
          <RouterLink to="/works"><NavIcon name="music" />{{ t('我的音乐') }}</RouterLink>
          <RouterLink v-if="analyticsAllowed" to="/analytics"><NavIcon name="dashboard" />{{ t('数据看板') }}</RouterLink>
          <button type="button" class="account-sign-out" :disabled="accountLoggingOut" @click="signOut"><NavIcon name="logout" />{{ accountLoggingOut ? t('正在处理…') : t('退出登录') }}</button>
        </nav>
        <p v-if="error" class="account-menu-error" role="alert">{{ t(error) }}</p>
      </div>
    </template>
  </div>
</template>
<style scoped>
.user-account { position: relative; flex: 0 0 auto; }
.account-login, .account-trigger { display: inline-flex; align-items: center; justify-content: center; gap: 7px; min-height: 40px; padding: 6px 10px; border: 1px solid var(--line); border-radius: 24px; background: var(--surface); color: var(--ink); font-size: 12px; white-space: nowrap; }
.account-login:hover, .account-trigger:hover, .account-login.is-active, .account-trigger.is-active { color: var(--ink); background: var(--surface-raised); border-color: var(--accent-border); }
.account-login { min-width:128px; min-height:43px; padding:11px 24px; border:0; border-radius:28px; background:#ff432d; color:#fff; font-weight:700; }
.account-login:hover,.account-login.is-active { background:#df3d29; color:#fff; border-color:transparent; }
.account-login:focus-visible { outline:2px solid var(--accent-text); outline-offset:3px; }
.account-login-icon { display:none; }
.account-trigger { padding: 4px 9px 4px 4px; }
.account-trigger-icon { width: 21px; height: 21px; margin: 0 2px; color: var(--accent-text); }
.account-trigger-avatar { display: grid; place-items: center; width: 30px; height: 30px; flex: 0 0 auto; border: 1px solid #f294784f; border-radius: 50%; background: linear-gradient(145deg, #ff987b, #b7352b); color: #fff3e9; font-size: 11px; font-weight: 650; }
.account-trigger-name { max-width: 95px; overflow: hidden; text-overflow: ellipsis; }
.is-account-page .account-trigger-name { max-width: 155px; }
.account-chevron { width: 13px; height: 13px; flex: 0 0 auto; color: #99a4b3; }
.account-popover { position: absolute; z-index: 100; right: 0; top: calc(100% + 12px); width: 260px; max-width: calc(100vw - 32px); max-height: min(420px, calc(100svh - 100px)); overflow-y: auto; padding: 9px; border: 1px solid var(--line); border-radius: 15px; background: var(--surface); box-shadow: 0 16px 45px #71444f20; }
.account-popover-identity { display: grid; gap: 4px; padding: 10px 12px 13px; margin-bottom: 6px; border-bottom: 1px solid var(--line); min-width: 0; }
.account-popover-identity strong { color: var(--ink); font-size: 13px; overflow-wrap: anywhere; }
.account-popover-identity span { color: var(--muted); font-size: 11px; overflow-wrap: anywhere; }
.account-contact { display: flex; align-items: flex-start; gap: 8px; min-width: 0; }
.account-contact span { flex: 1; min-width: 0; user-select: text; cursor: text; }
.account-copy { flex: 0 0 auto; padding: 3px 7px; border: 1px solid var(--line); border-radius: 6px; color: var(--accent-text); background: var(--surface); font-size: 11px; cursor: pointer; }
.account-copy:hover { background: var(--accent-soft); }
.account-copy:focus-visible { outline: 2px solid var(--accent-text); outline-offset: 2px; }
.account-popover-identity small { color: var(--muted); font-size: 10px; }
.account-popover nav { display: grid; gap: 3px; }
.account-popover nav a, .account-popover nav button { display: flex; align-items: center; gap: 11px; width: 100%; min-height: 42px; padding: 10px 12px; border-radius: 8px; color: var(--ink); font-size: 12px; text-align: left; }
.account-popover nav a:hover, .account-popover nav button:hover { background: var(--accent-soft); color: var(--accent-text); }
.account-popover nav svg { width: 17px; height: 17px; flex: 0 0 auto; color: var(--muted); }
.account-popover nav a[aria-current="page"], .account-popover nav a[aria-current="page"] svg { color: var(--accent-text); }
.account-popover nav a[aria-current="page"] { font-weight: 700; }
.account-popover nav .account-sign-out { margin-top: 4px; color: var(--accent-text); }
.account-sign-out:disabled { opacity: .5; }
.account-menu-error { margin: 6px 10px; color: var(--danger); font-size: 11px; line-height: 1.7; }
@media (max-width: 600px) {
  .account-trigger-name { display: none; }
  .account-login { min-width:0; min-height:37px; padding:9px 12px; font-size:11px; }
  .account-trigger { gap: 4px; padding-right: 7px; }
  .account-popover { position: fixed; top: 80px; right: 16px; }
}
</style>
