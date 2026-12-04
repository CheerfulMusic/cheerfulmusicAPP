import { computed, ref } from 'vue'
import { analyticsDecision, setAnalyticsEnabled } from './track'

export type ConsentState = 'undecided' | 'accepted' | 'rejected'

function readState(): ConsentState {
  const decision = analyticsDecision()
  return decision === true ? 'accepted' : decision === false ? 'rejected' : 'undecided'
}

// 单例响应式状态：全站共享同一份同意决定。
const state = ref<ConsentState>(readState())
const settingsOpen = ref(false)
const privacyIssue = ref<'' | 'diagnostics-unavailable' | 'cleanup-unconfirmed'>('')

/**
 * 分析数据采集同意的轻量状态管理。
 * 严格遵循：不默认同意、接受/拒绝/撤回三种显式操作、用现有 OPT_OUT_KEY 持久化避免重复弹窗。
 * 与登录、注册、服务条款授权完全解耦——这是一条独立的分析 Cookie 同意。
 */
export function useAnalyticsConsent() {
  function sync() { state.value = readState() }
  function accept() { setAnalyticsEnabled(true); sync() }
  function reject() { setAnalyticsEnabled(false); sync() }
  function withdraw() { setAnalyticsEnabled(false); sync() }   // 已接受 → 撤回
  function manage() { sync(); settingsOpen.value = true }     // 打开设置不改变现有授权。
  function closeSettings() { settingsOpen.value = false }

  return {
    state,
    settingsOpen,
    privacyIssue,
    isUndecided: computed(() => state.value === 'undecided'),
    isAccepted: computed(() => state.value === 'accepted'),
    isRejected: computed(() => state.value === 'rejected'),
    accept, reject, withdraw, manage, closeSettings, sync,
  }
}
