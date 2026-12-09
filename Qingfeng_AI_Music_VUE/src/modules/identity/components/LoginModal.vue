<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { locale, t } from '../../../shared/i18n'
import { ApiError, ensureCreator, resetCreatorSession } from '../../../shared/http/api-client'
import { hideLoginDialog, loginDialogGoogleLink as linkingGoogle, loginDialogOpen } from '../../../shared/identity/login-dialog'
import { rememberDiscoverSongGoogleReturn } from '../../../shared/identity/creation-login-gate'
import { refreshAccountState } from '../../../shared/identity/account-state'
import { refreshLogtoState, resetLogtoState } from '../../../shared/identity/logto-state'
import { beginGoogleLogin } from '../api/google-login'
import { linkGoogleWithEmailCode, readNativeLoginStatus, readPendingGoogleLink, registerWithEmail, resetEmailPassword, sendLoginCode, signInWithEmail, signInWithEmailCode, signInWithPhone, type CodePurpose, type NativeLoginStatus } from '../api/native-login'
import { callingCode, countryOptions, internationalSmsPhone, smsRegionAvailable, type PhoneCountry } from '../model/international-phone'
import { validNewPassword, loginCodeKey, nativeLoginError, resendSeconds } from '../model/native-login'
import { validateLoginIdentifier } from '../model/login-identifier'
import GoogleMark from './GoogleMark.vue'

type EmailMode = 'sign-in' | 'register' | 'reset' | 'code'
type Field = 'identifier' | 'password' | 'code' | ''
const route = useRoute()
const dialog = ref<HTMLDialogElement>(), closeButton = ref<HTMLButtonElement>(), form = ref<HTMLFormElement>()
const method = ref<'email' | 'phone'>('email'), emailMode = ref<EmailMode>('sign-in')
const email = ref(''), phone = ref(''), country = ref<PhoneCountry>('CN'), password = ref(''), code = ref('')
const showPassword = ref(false), nativeLoading = ref(false), nativeFailed = ref(false)
const googleReady = ref(false), googleLoading = ref(false), googleFailed = ref(false)
const nativeStatus = ref<NativeLoginStatus>(), busy = ref(false), sending = ref(false), openingGoogle = ref(false)
const googleLinkEmail = ref(''), googleLinkLoading = ref(false)
const error = ref(''), notice = ref(''), fieldError = ref<Field>(''), sentCodeKey = ref('')
const now = ref(Date.now()), resendAt = ref<Record<string, number>>({})
let ticker: ReturnType<typeof setInterval> | undefined
let cancelDirectoryDelay: (() => void) | undefined
let epoch = 0, returnFocus: HTMLElement | null = null
const countries = computed(() => countryOptions(locale.value))
const selectedCallingCode = computed(() => callingCode(country.value))
const passwordAvailable = computed(() => nativeStatus.value?.emailPasswordEnabled === true)
const emailUsesCode = computed(() => linkingGoogle.value || emailMode.value === 'code' || !passwordAvailable.value)
const codePurpose = computed<CodePurpose>(() => linkingGoogle.value ? 'google-link'
  : method.value === 'phone' || emailUsesCode.value ? 'sign-in' : emailMode.value === 'reset' ? 'reset' : 'register')
const needsCode = computed(() => method.value === 'phone' || emailUsesCode.value || emailMode.value !== 'sign-in')
const needsPassword = computed(() => method.value === 'email' && !emailUsesCode.value)
const parsedPhone = computed(() => internationalSmsPhone(phone.value, country.value))
const normalizedIdentifier = computed(() => {
  if (linkingGoogle.value) return googleLinkEmail.value
  if (method.value === 'phone') return parsedPhone.value?.number || ''
  const value = validateLoginIdentifier('email', email.value)
  return value.valid ? value.value : ''
})
const codeKey = computed(() => normalizedIdentifier.value ? loginCodeKey(method.value, normalizedIdentifier.value, codePurpose.value) : '')
const remaining = computed(() => resendSeconds(resendAt.value[codeKey.value] || 0, now.value))
const locked = computed(() => busy.value || sending.value || openingGoogle.value)
const phoneRegionAvailable = computed(() => smsRegionAvailable(nativeStatus.value?.phoneEnabled === true,
  nativeStatus.value?.phoneAllowedRegions, parsedPhone.value?.region || country.value))
const phoneRegionUnavailable = computed(() => method.value === 'phone' && nativeStatus.value?.phoneEnabled === true && !phoneRegionAvailable.value)
const regionMessage = computed(() => nativeStatus.value?.emailPasswordEnabled || nativeStatus.value?.emailCodeEnabled
  ? '该地区短信暂未开通，请使用邮箱登录。' : '该地区短信暂未开通。')
const nativeChannelReady = computed(() => method.value === 'phone' ? nativeStatus.value?.phoneEnabled === true && !phoneRegionUnavailable.value
  : emailMode.value === 'reset' ? nativeStatus.value?.passwordResetEnabled === true && nativeStatus.value.emailCodeEnabled
  : emailUsesCode.value || emailMode.value !== 'sign-in' ? nativeStatus.value?.emailCodeEnabled === true : passwordAvailable.value)
const channelReady = computed(() => nativeChannelReady.value && (!linkingGoogle.value || Boolean(googleLinkEmail.value)))
const submitLabel = computed(() => linkingGoogle.value ? '绑定 Google 账号'
  : method.value === 'phone' || emailUsesCode.value ? '登录 / 注册' : emailMode.value === 'register' ? '注册并开始创作' : emailMode.value === 'reset' ? '重设密码' : '登录')
const summitLogin = computed(() => route.name === 'music-event')
const title = computed(() => linkingGoogle.value ? '绑定 Google 账号'
  : emailMode.value === 'reset' && needsPassword.value ? '重设密码'
  : summitLogin.value ? '登录纽约 AI 峰会' : '欢迎来到 Cheerful Music')

// Editing or closing the dialog clears the typed code. The server keeps the last issued challenge.
watch(codeKey, () => { code.value = ''; cancelDirectoryDelay?.() })
watch([code, password], () => cancelDirectoryDelay?.())
watch([loginDialogOpen, linkingGoogle], async ([open, binding]) => {
  if (!open) { if (dialog.value?.open) dialog.value.close(); return }
  if (!dialog.value?.open) returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  method.value = 'email'; emailMode.value = summitLogin.value ? 'code' : 'sign-in'
  email.value = ''; phone.value = ''; password.value = ''; code.value = ''; country.value = 'CN'
  clearGoogleLink(); googleLinkLoading.value = binding
  showPassword.value = false; error.value = ''; notice.value = ''; fieldError.value = ''
  const version = ++epoch
  await nextTick()
  if (!loginDialogOpen.value || version !== epoch || !dialog.value) return
  if (!dialog.value.open) dialog.value.showModal()
  closeButton.value?.focus()
  if (ticker) clearInterval(ticker)
  now.value = Date.now()
  ticker = setInterval(() => { now.value = Date.now() }, 1000)
  void loadNativeStatus(version)
  if (binding) void loadGoogleLink(version)
  else void loadGoogleStatus(version)
}, { immediate: true })
watch(() => route.fullPath, () => { if (loginDialogOpen.value) hideLoginDialog() })
onBeforeUnmount(() => { epoch++; cancelDirectoryDelay?.(); if (ticker) clearInterval(ticker) })

function currentDialog(version: number) { return version === epoch && loginDialogOpen.value }
async function loadNativeStatus(version: number) {
  nativeLoading.value = true; nativeFailed.value = false; nativeStatus.value = undefined
  try {
    const status = await readNativeLoginStatus()
    if (currentDialog(version)) {
      nativeStatus.value = status
      if (status.emailCodePreferred && emailMode.value === 'sign-in' && !password.value) emailMode.value = 'code'
    }
  } catch {
    if (currentDialog(version)) nativeFailed.value = true
  } finally {
    if (currentDialog(version)) nativeLoading.value = false
  }
}
async function loadGoogleLink(version: number) {
  try {
    const pending = await readPendingGoogleLink()
    if (!currentDialog(version) || !linkingGoogle.value) return
    const address = validateLoginIdentifier('email', pending.email)
    if (!address.valid) throw new Error('Invalid pending email')
    googleLinkEmail.value = address.value
  } catch {
    if (currentDialog(version) && linkingGoogle.value) error.value = '无法读取这次授权的邮箱。请关闭弹窗后重新使用 Google 登录。'
  } finally {
    if (currentDialog(version)) googleLinkLoading.value = false
  }
}
async function loadGoogleStatus(version: number) {
  googleReady.value = false; googleLoading.value = true; googleFailed.value = false
  try {
    const status = await refreshAccountState()
    if (currentDialog(version)) googleReady.value = status.enabled
  } catch {
    if (currentDialog(version)) googleFailed.value = true
  } finally {
    if (currentDialog(version)) googleLoading.value = false
  }
}
function retryStatus() {
  if (!nativeLoading.value && (nativeFailed.value || !channelReady.value)) void loadNativeStatus(epoch)
  if (!linkingGoogle.value && googleFailed.value && !googleLoading.value) void loadGoogleStatus(epoch)
}
function close() { hideLoginDialog() }
function onClosed() {
  epoch++
  cancelDirectoryDelay?.()
  if (ticker) { clearInterval(ticker); ticker = undefined }
  password.value = ''; code.value = ''; email.value = ''; phone.value = ''
  clearGoogleLink()
  error.value = ''; notice.value = ''; fieldError.value = ''
  hideLoginDialog()
  if (returnFocus?.isConnected) returnFocus.focus()
  returnFocus = null
}
function clearGoogleLink() {
  if (googleLinkEmail.value) {
    const key = loginCodeKey('email', googleLinkEmail.value, 'google-link')
    delete resendAt.value[key]
    if (sentCodeKey.value === key) sentCodeKey.value = ''
  }
  googleLinkEmail.value = ''; googleLinkLoading.value = false
}
function onBackdropClick(event: MouseEvent) { event.stopPropagation() }
function changeMethod(next: 'email' | 'phone') {
  if (locked.value) return
  method.value = next
  emailMode.value = summitLogin.value || nativeStatus.value?.emailCodePreferred ? 'code' : 'sign-in'
  clearSensitive()
}
function changeMode(next: EmailMode) {
  if (locked.value || next === 'reset' && !nativeStatus.value?.passwordResetEnabled) return
  emailMode.value = next; clearSensitive()
}
function clearSensitive() {
  password.value = ''; code.value = ''; showPassword.value = false
  error.value = ''; notice.value = ''; fieldError.value = ''
}
function clearError() { error.value = ''; fieldError.value = '' }
function identifierEdited() { clearError(); notice.value = '' }
function invalid(message: string, field: Field) {
  error.value = message; fieldError.value = field
  void nextTick(() => form.value?.querySelector<HTMLElement>('[aria-invalid="true"]')?.focus())
}
function checkIdentifier() {
  if (normalizedIdentifier.value) return true
  invalid(method.value === 'phone' ? '请选择国家或地区，并输入有效的手机号。' : '请输入有效的电子邮箱地址。', 'identifier')
  return false
}
function isDirectoryBusy(failure: unknown): failure is ApiError & { status: 429, code: 'LOGIN_DIRECTORY_BUSY' } {
  return failure instanceof ApiError && failure.status === 429 && failure.code === 'LOGIN_DIRECTORY_BUSY'
}
async function retryDirectory<T>(request: () => Promise<T>, isCurrent: () => boolean): Promise<T> {
  const deadline = Date.now() + 20_000
  for (let retries = 0; ; retries++) {
    try { return await request() }
    catch (failure) {
      if (!isDirectoryBusy(failure) || retries === 6 || !isCurrent()) throw failure
      const delay = Math.max(2, failure.retryAfter ?? 2) * 1000 + Math.floor(Math.random() * 301)
      if (Date.now() + delay > deadline) throw failure
      notice.value = '登录请求较多，正在排队，请稍候。'
      const waited = await new Promise<boolean>(resolve => {
        const timer = setTimeout(() => resolve(true), delay)
        cancelDirectoryDelay = () => { clearTimeout(timer); notice.value = ''; resolve(false) }
      })
      cancelDirectoryDelay = undefined
      if (!waited || !isCurrent() || Date.now() > deadline) throw failure
    }
  }
}
function showFailure(failure: unknown, requestingCode = false) {
  const api = failure instanceof ApiError ? failure : undefined
  notice.value = ''
  error.value = api?.code === 'LOGIN_REGION_UNAVAILABLE' ? regionMessage.value : nativeLoginError(api?.code, api?.status)
  if (api?.code === 'LOGIN_FLOW_EXPIRED') {
    delete resendAt.value[codeKey.value]
    code.value = ''; sentCodeKey.value = ''
    if (linkingGoogle.value) error.value = '请重新发送验证码。如果仍然失败，请关闭弹窗后重新使用 Google 登录。'
  }
  if (api?.status === 429 && codeKey.value && (requestingCode || !isDirectoryBusy(api))) {
    now.value = Date.now()
    resendAt.value = { ...resendAt.value, [codeKey.value]: now.value + (api.retryAfter || 60) * 1000 }
  }
}
async function sendCode() {
  if (locked.value || remaining.value || !channelReady.value || !checkIdentifier()) return
  const version = epoch, key = codeKey.value, identifier = normalizedIdentifier.value
  const channel = method.value, purpose = codePurpose.value
  const codeLocale = locale.value
  const isCurrent = () => currentDialog(version) && dialog.value?.open === true && key === codeKey.value
  sending.value = true; error.value = ''; notice.value = ''
  try {
    const result = await retryDirectory(() => sendLoginCode(channel, identifier, purpose, codeLocale), isCurrent)
    if (purpose === 'google-link' && !isCurrent()) return
    resendAt.value = { ...resendAt.value, [key]: Date.now() + Math.max(1, result.resendAfter) * 1000 }
    now.value = Date.now()
    sentCodeKey.value = key
    if (!isCurrent()) return
    notice.value = channel === 'phone' ? '验证码已发送，请查收短信。' : '验证码已发送，请查收邮箱（包括垃圾邮件）。'
    await nextTick(); form.value?.querySelector<HTMLInputElement>('#login-code')?.focus()
  } catch (failure) { if (isCurrent()) showFailure(failure, true) }
  finally { sending.value = false }
}
async function refreshAccountAfterSessionChange() {
  resetLogtoState()
  resetCreatorSession()
  await Promise.allSettled([refreshAccountState(), refreshLogtoState()])
  resetCreatorSession()
  await ensureCreator().catch(() => undefined)
  window.dispatchEvent(new Event('qingfeng:identity-changed'))
}
async function submit() {
  if (locked.value || !channelReady.value || !checkIdentifier()) return
  if (needsCode.value && (sentCodeKey.value !== codeKey.value || !/^\d{6}$/.test(code.value.trim()))) {
    invalid('请先发送验证码，再输入收到的6位验证码。', 'code'); return
  }
  if (needsPassword.value) {
    if (!password.value || password.value.length > 128) { invalid('请输入密码。', 'password'); return }
    if (emailMode.value !== 'sign-in' && !validNewPassword(password.value)) {
      invalid('密码长度须为8至128位。', 'password'); return
    }
  }
  const version = epoch, identifier = normalizedIdentifier.value, key = codeKey.value
  const verificationCode = code.value.trim(), submittedPassword = password.value
  const isCurrent = () => currentDialog(version) && dialog.value?.open === true && key === codeKey.value &&
    verificationCode === code.value.trim() && submittedPassword === password.value
  let keepPassword = false
  busy.value = true; error.value = ''; notice.value = ''
  try {
    if (linkingGoogle.value) await linkGoogleWithEmailCode(identifier, verificationCode)
    else if (method.value === 'phone') await retryDirectory(() => signInWithPhone(identifier, verificationCode), isCurrent)
    else if (emailUsesCode.value) await retryDirectory(() => signInWithEmailCode(identifier, verificationCode), isCurrent)
    else if (emailMode.value === 'reset') {
      await resetEmailPassword(identifier, password.value, code.value.trim())
      sentCodeKey.value = ''
      await refreshAccountAfterSessionChange()
      if (version === epoch && loginDialogOpen.value) { emailMode.value = 'sign-in'; clearSensitive(); notice.value = '密码已重设，请使用新密码登录。' }
      return
    } else if (emailMode.value === 'register') {
      await retryDirectory(() => registerWithEmail(identifier, submittedPassword, verificationCode), isCurrent)
    }
    else await signInWithEmail(identifier, password.value)
    sentCodeKey.value = ''
    // The session cookie has already changed. Refresh shared state even if the dialog was closed meanwhile.
    await refreshAccountAfterSessionChange()
    if (version === epoch && loginDialogOpen.value) close()
  } catch (failure) {
    if (isCurrent()) {
      keepPassword = isDirectoryBusy(failure)
      showFailure(failure)
    }
  } finally {
    busy.value = false
    if (version === epoch && !keepPassword) password.value = ''
  }
}
async function continueWithGoogle() {
  if (locked.value || googleLoading.value || !googleReady.value) return
  openingGoogle.value = true; error.value = ''
  const version = epoch
  try {
    const url = await beginGoogleLogin()
    if (version === epoch && loginDialogOpen.value) {
      if (route.name === 'discover-song') rememberDiscoverSongGoogleReturn(route.fullPath)
      window.location.assign(url)
    }
  } catch { if (version === epoch && loginDialogOpen.value) error.value = '暂时无法开始 Google 登录，请稍后重试。' }
  finally { openingGoogle.value = false }
}
</script>

<template>
  <dialog ref="dialog" class="login-modal" aria-modal="true" aria-labelledby="login-title" :aria-describedby="linkingGoogle ? 'login-description' : 'login-description login-bonus'" @click="onBackdropClick" @close="onClosed">
    <div class="login-card">
      <svg class="corner-wave wave-top" viewBox="0 0 240 110" aria-hidden="true"><path d="M0 60C62-2 105 11 157 63S221 98 240 74V110H0Z" fill="#ff756b" opacity=".1"/><path d="M0 85C57 17 98 31 150 73S213 120 240 91" fill="none" stroke="white" stroke-width="2" opacity=".8"/></svg>
      <svg class="corner-wave wave-bottom" viewBox="0 0 240 170" aria-hidden="true"><path d="M0 0C83 37 42 96 144 117S209 153 240 170H0Z" fill="#ff776e" opacity=".08"/><path d="M0 88C81 39 106 156 240 170H0Z" fill="#ff766c" opacity=".13"/><path d="M0 80C84 30 111 149 240 161" fill="none" stroke="white" stroke-width="2"/></svg>
      <header class="login-brand"><img src="/brand/logo-symbol.svg" alt="" width="35" height="35"><strong>Cheerful Music</strong></header>
      <button ref="closeButton" class="close-button" type="button" :aria-label="t(linkingGoogle ? '关闭' : '关闭登录弹窗')" @click="close"><svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="m6 6 12 12M18 6 6 18" stroke="currentColor" stroke-width="1.7" stroke-linecap="round"/></svg></button>
      <div class="login-content">
        <h2 id="login-title">{{ t(title) }}</h2>
        <p id="login-description" class="login-description">{{ t(linkingGoogle ? '请验证 Google 账号使用的邮箱，确认绑定到你的已有账号。' : summitLogin ? '登录后自动签到，解锁峰会创作。' : '登录账号，开启你的音乐之旅') }}</p>
        <p v-if="!linkingGoogle" id="login-bonus" class="login-bonus"><svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M4 11h16v10H4zM2 7h20v4H2zM12 7v14M12 7H8.5A2.5 2.5 0 1 1 11 4.5L12 7Zm0 0h3.5A2.5 2.5 0 1 0 13 4.5L12 7Z" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"/></svg><span>{{ t('新用户首次注册赠送19积分，每个账号限领一次。') }}</span></p>

        <div v-if="!linkingGoogle" class="social-options" :aria-label="t('社交账号登录')">
          <button class="social-button" type="button" :disabled="googleLoading || !googleReady || locked" :aria-busy="openingGoogle" @click="continueWithGoogle"><GoogleMark/><span>{{ t(openingGoogle ? '正在前往 Google…' : '使用 Google 继续') }}</span><small v-if="googleLoading">{{ t('检查中…') }}</small><small v-else-if="!googleReady">{{ t('暂不可用') }}</small></button>
        </div>

        <div v-if="!linkingGoogle" class="divider"><span>{{ t('或使用邮箱 / 手机号登录') }}</span></div>
        <div v-if="!linkingGoogle" class="method-switch" role="group" :aria-label="t('登录方式')">
          <button type="button" :aria-pressed="method === 'email'" :disabled="locked" @click="changeMethod('email')">{{ t('邮箱登录') }}</button>
          <button type="button" :aria-pressed="method === 'phone'" :disabled="locked" @click="changeMethod('phone')">{{ t('手机号登录') }}</button>
        </div>
        <p v-if="!linkingGoogle && method === 'email' && emailMode !== 'sign-in' && emailMode !== 'code'" class="mode-caption">{{ t(emailMode === 'register' ? '验证邮箱，创建你的音乐账号' : '验证邮箱，设置新的登录密码') }}</p>
        <form ref="form" class="login-form" novalidate :aria-busy="busy" @submit.prevent="submit">
          <template v-if="method === 'email'">
            <label class="field-heading" for="login-email">{{ t('电子邮箱') }}</label>
            <div class="pill-input"><input v-if="linkingGoogle" id="login-email" :value="googleLinkEmail" type="email" readonly autocomplete="off" aria-describedby="login-feedback"><input v-else id="login-email" v-model="email" type="email" inputmode="email" autocomplete="email" maxlength="254" :disabled="locked" :aria-invalid="fieldError === 'identifier'" aria-describedby="login-feedback" :placeholder="t('请输入邮箱地址')" @input="identifierEdited"></div>
          </template>
          <template v-else>
            <label class="field-heading" for="login-phone">{{ t('手机号') }}</label>
            <div class="pill-input phone-input"><div class="country-selector"><select v-model="country" :disabled="locked" :aria-label="t('国家或地区及区号')" @change="identifierEdited"><option v-for="item in countries" :key="item.country" :value="item.country">{{ item.name }} {{ item.code }}</option></select><span aria-hidden="true">{{ country }} {{ selectedCallingCode }} <svg viewBox="0 0 12 12" fill="none"><path d="m3 4.5 3 3 3-3" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/></svg></span></div><input id="login-phone" v-model="phone" type="tel" inputmode="tel" autocomplete="tel-national" maxlength="32" :disabled="locked" :aria-invalid="fieldError === 'identifier'" aria-describedby="login-feedback" :placeholder="t('请输入手机号')" @input="identifierEdited"></div>
          </template>

          <template v-if="needsCode">
            <label class="field-heading" for="login-code">{{ t('验证码') }}</label>
            <div class="pill-input code-input"><input id="login-code" v-model="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" :disabled="locked || (linkingGoogle && !channelReady)" :aria-invalid="fieldError === 'code'" aria-describedby="login-feedback" :placeholder="t('请输入6位验证码')" @input="clearError"><button type="button" class="send-code" :disabled="locked || remaining > 0 || !channelReady || nativeLoading" :aria-busy="sending" @click="sendCode">{{ sending ? t('发送中…') : remaining > 0 ? t('{seconds}秒后重发', {seconds: remaining}) : t('发送验证码') }}</button></div>
          </template>

          <template v-if="needsPassword">
            <div class="field-heading password-heading"><label for="login-password">{{ t(emailMode === 'sign-in' ? '密码' : '设置密码') }}</label><button v-if="emailMode === 'sign-in' && nativeStatus?.passwordResetEnabled" type="button" :disabled="locked" @click="changeMode('reset')">{{ t('忘记密码？') }}</button></div>
            <div class="pill-input"><input id="login-password" v-model="password" :type="showPassword ? 'text' : 'password'" :autocomplete="emailMode === 'sign-in' ? 'current-password' : 'new-password'" maxlength="128" :disabled="locked" :aria-invalid="fieldError === 'password'" :aria-describedby="emailMode === 'sign-in' ? 'login-feedback' : 'password-hint login-feedback'" :placeholder="t(emailMode === 'sign-in' ? '请输入密码' : '8至128位，可使用纯数字或英文')" @input="clearError"><button class="password-visibility" type="button" :aria-label="t(showPassword ? '隐藏密码' : '显示密码')" :aria-pressed="showPassword" @click="showPassword = !showPassword"><svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12Z" stroke="currentColor" stroke-width="1.6"/><circle cx="12" cy="12" r="3" stroke="currentColor" stroke-width="1.6"/><path v-if="!showPassword" d="m4 3 16 18" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/></svg></button></div>
            <p v-if="emailMode !== 'sign-in'" id="password-hint" class="password-hint">{{ t('使用8至128位字符，可使用纯数字、纯英文或混合字符。') }}</p>
          </template>
          <div id="login-feedback" class="form-feedback" :class="{'has-error':error}" :role="error ? 'alert' : 'status'" aria-live="polite"><p v-if="error">{{ t(error) }}</p><p v-else-if="googleLinkLoading">{{ t('正在读取 Google 授权邮箱…') }}</p><p v-else-if="nativeLoading">{{ t('正在检查登录服务…') }}</p><p v-else-if="nativeFailed">{{ t('登录服务状态加载失败，请重新检查。') }}</p><p v-else-if="method === 'phone' && nativeStatus && !nativeStatus.phoneEnabled">{{ t('短信登录暂未开通，请选择其他登录方式。') }}</p><p v-else-if="phoneRegionUnavailable">{{ t(regionMessage) }}</p><p v-else-if="!channelReady">{{ t('当前登录方式暂不可用，请稍后重试。') }}</p><p v-else-if="notice">{{ t(notice) }}</p><p v-else-if="!linkingGoogle && (method === 'phone' || emailUsesCode)">{{ t('未注册的账号验证后将自动创建。') }}</p></div>
          <button class="continue-button" type="submit" :disabled="locked || nativeLoading || !channelReady">{{ t(busy ? '正在处理…' : submitLabel) }}</button>
        </form>
        <div v-if="!linkingGoogle && method === 'email'" class="register-option"><template v-if="emailMode === 'sign-in' && passwordAvailable"><span>{{ t('还没有账号？') }}</span><button type="button" :disabled="locked" @click="changeMode('register')">{{ t('立即注册') }} <span aria-hidden="true">→</span></button></template><template v-else-if="passwordAvailable"><span>{{ t('已有账号？') }}</span><button type="button" :disabled="locked" @click="changeMode('sign-in')">{{ t('返回登录') }} <span aria-hidden="true">→</span></button></template></div>
        <button v-if="!linkingGoogle && method === 'email' && passwordAvailable && emailMode === 'sign-in' && nativeStatus?.emailCodeEnabled" type="button" class="alternate-mode" :disabled="locked" @click="changeMode('code')">{{ t('使用验证码登录') }}</button>
        <button v-if="nativeFailed || (!linkingGoogle && googleFailed) || (nativeStatus && method === 'phone' && !channelReady)" type="button" class="retry-status" :disabled="locked" @click="retryStatus">{{ t('重新检查登录服务') }}</button>
        <p v-if="!linkingGoogle" class="legal-note">{{ locale === 'en' ? 'By continuing, you agree to our' : '继续即表示你同意' }} <a href="/legal/terms.html" target="_blank" rel="noopener noreferrer">{{ locale === 'en' ? 'Terms of Service' : '服务条款' }}</a> {{ locale === 'en' ? 'and' : '与' }} <a href="/legal/privacy.html" target="_blank" rel="noopener noreferrer">{{ locale === 'en' ? 'Privacy Policy' : '隐私政策' }}</a></p>
      </div>
    </div>
  </dialog>
</template>

<style scoped>
.login-modal { width:min(580px,calc(100% - 32px)); max-width:none; max-height:calc(100svh - 32px); margin:auto; padding:0; overflow-y:auto; overscroll-behavior:contain; border:1px solid #f3e8e8; border-radius:24px; background:#fffdfd; color:#282525; box-shadow:0 28px 110px #21171745; scrollbar-width:thin; }
.login-modal::backdrop { background:#25222a75; backdrop-filter:blur(4px); }
.login-card { position:relative; overflow:hidden; padding:24px 38px 25px; background:linear-gradient(125deg,#fffafa 0%,#fff 48%,#fff8fa 100%); }
.login-card > :not(.corner-wave) { position:relative; z-index:1; }.corner-wave { position:absolute; pointer-events:none; width:220px; }.wave-top { right:-5px; top:24px; }.wave-bottom { bottom:0; left:0; width:260px; }
.login-brand { display:flex; align-items:center; gap:10px; width:fit-content; margin-left:-9px; }.login-brand img { display:block; width:35px; height:35px; }.login-brand strong { color:#171616; font-size:19px; letter-spacing:-.04em; font-weight:750; }
.login-card > .close-button { position:absolute; top:24px; right:25px; display:grid; place-items:center; width:32px; height:32px; padding:6px; border:0; border-radius:50%; background:transparent; color:#807b78; }.close-button:hover { background:#f7edeb; color:#3b3330; }.close-button svg { width:23px; height:23px; }
.login-content { margin-top:25px; text-align:center; }.login-content h2 { margin:0; color:#171616; font-size:clamp(22px,4vw,29px); font-weight:760; letter-spacing:-.055em; line-height:1.4; }.login-description { margin:8px 0 18px; color:#868181; font-size:14px; line-height:1.6; }
.login-bonus { display:flex; align-items:center; justify-content:center; gap:9px; margin:0 -12px 19px; padding:10px 12px; border-radius:15px; background:#ffeceb; color:#dc4c35; font-size:12px; line-height:1.6; font-weight:650; }.login-bonus svg { width:20px; height:20px; flex:none; }
.social-options { display:grid; gap:10px; }.social-button { position:relative; display:flex; align-items:center; width:100%; min-height:44px; padding:10px 17px; border:1px solid #dcdadb; border-radius:17px; background:#ffffff91; color:#262323; box-shadow:inset 0 0 0 1px #f4f1f1; }.social-button:not(:disabled):hover { border-color:#eea597; background:#fff5f1; }.social-button svg { flex:none; width:23px; height:23px; }.social-button span { flex:1; padding:0 35px 0 12px; font-size:14px; font-weight:650; line-height:1.5; }.social-button small { position:absolute; right:13px; color:#8e8783; font-size:10px; }.social-button:disabled { background:#f6f5f5; color:#928d8b; cursor:not-allowed; }
.divider { display:flex; align-items:center; gap:13px; margin:21px 0 16px; color:#999393; font-size:12px; line-height:1.5; }.divider::before,.divider::after { content:''; height:1px; flex:1; background:#ede9e9; }.divider span { flex:none; }
.method-switch { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:3px; margin-bottom:17px; padding:3px; border-radius:99px; background:#f1eff0; }.method-switch button { min-height:36px; padding:7px 10px; border:1px solid transparent; border-radius:99px; background:transparent; color:#7d7777; font-size:14px; font-weight:650; line-height:1.4; }.method-switch button[aria-pressed=true] { border-color:#ffe0dc; background:#fff7f5; color:#db553b; box-shadow:0 2px 8px #b7603c13; }
.mode-caption { margin:-3px 0 14px; font-size:13px; color:#7a6b65; }.login-form { text-align:left; }.field-heading { display:block; margin:14px 0 7px; color:#4b4542; font-size:12px; font-weight:650; line-height:1.5; }.login-form > .field-heading:first-child { margin-top:0; }.password-heading { display:flex; align-items:center; justify-content:space-between; gap:12px; }.password-heading button { padding:0; color:#e45a42; font-size:12px; font-weight:650; }
.pill-input { display:flex; align-items:center; min-width:0; min-height:43px; overflow:hidden; border:1px solid #dcdadb; border-radius:18px; background:#ffffff91; box-shadow:inset 0 0 0 1px #f5f3f3; }.pill-input:focus-within { border-color:#e7a191; box-shadow:0 0 0 3px #fb7b641a; }.pill-input:has(input[aria-invalid=true]) { border-color:#d9503b; }.pill-input input { width:100%; min-width:0; padding:11px 15px; border:0; outline:0; background:transparent; color:#38312e; font:inherit; font-size:13px; opacity:1; }.pill-input input::placeholder { color:#a8a2a0; opacity:1; }.pill-input input:disabled { color:#8d827d; }
.password-visibility { display:grid; place-items:center; flex:none; width:40px; height:40px; padding:10px; margin-right:4px; color:#aaa39f; }.password-visibility svg { width:21px; height:21px; }.password-hint { margin:6px 2px 0; color:#a09189; font-size:10px; line-height:1.6; }
.country-selector { position:relative; flex:none; align-self:stretch; min-width:105px; border-right:1px solid #ece4e0; }.country-selector select { position:absolute; inset:0; z-index:1; width:100%; cursor:pointer; opacity:0; font-size:16px; }.country-selector span { display:flex; align-items:center; justify-content:center; gap:5px; height:100%; padding:0 10px; color:#72655f; font-size:12px; }.country-selector svg { width:12px; height:12px; }.country-selector:focus-within { outline:2px solid #e68e78; outline-offset:-3px; border-radius:16px 0 0 16px; }
.send-code { flex:none; min-width:94px; max-width:48%; margin-right:5px; padding:8px 10px; border-radius:13px; color:#de593d; font-size:12px; font-weight:650; line-height:1.5; }.send-code:not(:disabled):hover { background:#fff0eb; }.send-code:disabled { color:#aaa09a; cursor:not-allowed; }
.form-feedback { min-height:15px; margin:7px 2px 0; color:#8f857e; font-size:10px; line-height:1.5; }.form-feedback p { margin:0; }.form-feedback.has-error { color:#bb4131; }.continue-button { width:100%; min-height:46px; margin-top:9px; padding:10px 18px; border:0; border-radius:20px; background:linear-gradient(100deg,#ff5235,#ff432d); color:#fff; font-size:16px; font-weight:650; line-height:1.5; box-shadow:0 5px 12px #ff573015; }.continue-button:not(:disabled):hover { background:#eb432d; }.continue-button:disabled { background:#ee9b8c; cursor:not-allowed; box-shadow:none; }
.register-option { display:flex; justify-content:center; align-items:center; gap:7px; margin-top:16px; color:#8b817b; font-size:13px; line-height:1.5; }.register-option:empty { display:none; }.register-option button { padding:0; color:#e65639; font-weight:650; }.register-option button span { padding-left:5px; }.register-option button:disabled { opacity:.55; }.alternate-mode,.retry-status { margin-top:12px; padding:0; color:#c8513c; font-size:11px; text-decoration:underline; text-underline-offset:3px; }.legal-note { margin:19px 0 0; color:#aaa09a; font-size:10px; line-height:1.7; }.legal-note a { color:#c8513c; text-decoration:underline; text-underline-offset:2px; }
.login-modal button:focus-visible { outline:3px solid #f0ae99; outline-offset:3px; }.login-modal button:disabled { -webkit-tap-highlight-color:transparent; }
@media(max-width:620px) { .login-modal { width:calc(100% - 24px); max-height:calc(100svh - 24px); border-radius:21px; }.login-card { padding:21px 25px 21px; }.login-brand { margin-left:-5px; gap:8px; }.login-brand strong { font-size:18px; }.login-brand img { width:31px; height:31px; }.login-card > .close-button { top:20px; right:17px; }.login-content { margin-top:22px; }.login-content h2 { font-size:23px; }.login-description { font-size:12px; }.login-bonus { margin-inline:-5px; padding:9px 9px; font-size:11px; gap:7px; }.login-bonus svg { width:18px; height:18px; }.social-button { padding-inline:13px; }.social-button span { font-size:13px; }.pill-input input { font-size:16px; padding:11px 13px; }.field-heading { font-size:12px; }.continue-button { min-height:46px; }.wave-top { width:160px; }.wave-bottom { width:220px; } }
@media(max-width:360px) { .login-card { padding-inline:19px; }.login-content h2 { font-size:20px; }.login-bonus { align-items:flex-start; font-size:10px; }.social-button span { padding-left:6px; padding-right:34px; font-size:12px; }.social-button small { font-size:9px; right:9px; }.country-selector { min-width:92px; }.send-code { min-width:88px; padding-inline:7px; font-size:11px; }.divider { font-size:11px; gap:9px; }.method-switch button { font-size:13px; } }
@media(prefers-reduced-motion:reduce) { .login-modal { scroll-behavior:auto; } }
</style>
