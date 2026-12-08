import { shallowRef } from 'vue'
import { t } from '../i18n'

export function reviewPresentation(label: string, status?: string, error?: string, image = false) {
  const tone = error ? 'neutral' : status === 'REJECTED' ? 'rejected' : 'pending'
  const badge = error ? '状态待核对' : status === 'REJECTED' ? image ? '需更换' : '需修改' : '审核中'
  const summary = error ? '{label}状态待核对' : status === 'REJECTED'
    ? image ? '{label}需要更换' : '{label}需要修改' : '{label}审核中'
  return { visible: Boolean(error || status && status !== 'APPROVED'), tone, badge: t(badge), summary: t(summary, { label: t(label) }) }
}

export type ReviewPresentation = ReturnType<typeof reviewPresentation>

// One brief result at a time, shared by all image and text notices on the page.
export const reviewToast = shallowRef<{ owner: symbol; message: string }>()
let timer: ReturnType<typeof setTimeout> | undefined
export function clearReviewToast(owner: symbol) {
  if (reviewToast.value?.owner !== owner) return
  clearTimeout(timer)
  reviewToast.value = undefined
}
export function showReviewToast(owner: symbol, message: string) {
  clearTimeout(timer)
  reviewToast.value = { owner, message }
  timer = setTimeout(() => clearReviewToast(owner), 3200)
}
