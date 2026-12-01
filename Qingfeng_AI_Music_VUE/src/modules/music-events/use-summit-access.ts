import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError, apiUrl, ensureCreator, requestJson } from '../../shared/http/api-client'
import { showLoginDialog } from '../../shared/identity/login-dialog'
import { locale, t } from '../../shared/i18n'
import { readInviteStatus } from '../beta-access/api'

interface SummitStatus {
  open: boolean
  qualified: boolean
  awaitingLogin: boolean
  signedIn: boolean
}

const readStatus = () => requestJson<SummitStatus>('public/summit/status')

export function useSummitAccess(eventPath: string) {
  const route = useRoute()
  const router = useRouter()
  const status = ref<SummitStatus>()
  const errorKey = ref('')
  const loading = ref(true)
  const starting = ref(false)
  const scanKey = computed(() => route.hash.startsWith('#join=') ? route.hash.slice(6) : undefined)
  let requestId: string | undefined
  let active = true
  let operation = 0

  async function refresh(offerLogin = false) {
    const turn = ++operation
    loading.value = true
    errorKey.value = ''
    const key = scanKey.value
    const current = () => active && turn === operation
    try {
      if (key !== undefined) {
        const { csrfToken } = await readInviteStatus()
        if (!current()) return
        await requestJson('public/summit/scan', 'POST', { key }, 10000, { apiBase: apiUrl(''), csrf: csrfToken })
        if (!current()) return
        await router.replace({ path: eventPath, query: route.query, hash: '' })
      }
      let next = await readStatus()
      if (!current()) return
      const canCheckIn = next.awaitingLogin && next.signedIn
      if (canCheckIn) {
        await ensureCreator()
        if (!current()) return
        next = await requestJson<SummitStatus>('app/summit/check-in', 'POST', {})
      }
      if (!current()) return
      status.value = next
      if (canCheckIn && next.qualified && next.open) window.scrollTo({ top: 0, behavior: 'instant' })
      if (next.awaitingLogin && !next.signedIn && (offerLogin || key !== undefined)) showLoginDialog()
    } catch (cause) {
      if (!current()) return
      const code = cause instanceof ApiError ? cause.code : undefined
      if (code === 'SUMMIT_INVALID_QR' || code === 'SUMMIT_CLOSED') {
        await router.replace({ path: eventPath, query: route.query, hash: '' })
        if (current()) status.value = await readStatus().catch(() => undefined)
      }
      if (!current()) return
      errorKey.value = code === 'SUMMIT_CLOSED' ? '峰会签到与新建作品已关闭。'
        : code === 'SUMMIT_INVALID_QR' || code === 'SUMMIT_SCAN_EXPIRED' ? '现场签到链接无效或已过期，请重新扫码。'
          : '暂时无法确认峰会签到，请重试。'
    } finally {
      if (current()) loading.value = false
    }
  }

  async function start() {
    if (starting.value || !status.value?.qualified || !status.value.open) return
    starting.value = true
    errorKey.value = ''
    requestId ??= crypto.randomUUID()
    try {
      await ensureCreator()
      const work = await requestJson<{ id: string }>('app/summit/work', 'POST',
        { requestId, chinese: locale.value === 'zh-CN' })
      if (!active) return
      requestId = undefined
      await router.push({ name: 'studio', query: { work: work.id } })
    } catch (cause) {
      if (!active) return
      if (cause instanceof ApiError && (cause.code === 'SUMMIT_CLOSED' || cause.code === 'SUMMIT_CHECK_IN_REQUIRED' || cause.status === 401)) {
        await refresh()
      } else {
        errorKey.value = '暂时无法开启创作，请重试。'
      }
    } finally {
      starting.value = false
    }
  }

  const identityChanged = () => { void refresh() }
  onMounted(() => {
    void refresh(true)
    window.addEventListener('qingfeng:identity-changed', identityChanged)
  })
  watch(scanKey, key => { if (key !== undefined) void refresh(true) })
  onBeforeUnmount(() => {
    active = false
    window.removeEventListener('qingfeng:identity-changed', identityChanged)
  })

  const canCreate = computed(() => !loading.value && status.value?.qualified && status.value.open)
  const canResume = computed(() => !loading.value && status.value?.qualified && !status.value.open)
  const awaitingLogin = computed(() => !loading.value && !!status.value?.awaitingLogin)
  const message = computed(() => {
    if (errorKey.value) return t(errorKey.value)
    if (canCreate.value) return t('签到成功，可以开始峰会创作。')
    if (awaitingLogin.value) return t('登录后即可开始峰会创作。')
    if (status.value?.qualified) return t('峰会创作已结束。你仍可以在我的音乐完成和发布现场作品。')
    return t('现场嘉宾请扫码参与')
  })

  return { canCreate, canResume, awaitingLogin, loading, starting, message, errorKey, start,
    login: showLoginDialog, retry: () => refresh(true) }
}
