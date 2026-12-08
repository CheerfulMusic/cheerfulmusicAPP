import { readonly, shallowRef } from 'vue'
import { t } from '../i18n'

export interface CreationConfirmation {
  kind?: 'lyrics' | 'music'
  title: string
  message: string
  confirmLabel: string
  items?: { label: string; cost: number }[]
  total?: number
}

const current = shallowRef<CreationConfirmation | null>(null)
export const creationConfirmation = readonly(current)
let settle: ((accepted: boolean) => void) | undefined
let interrupt: ((reason: Error) => void) | undefined

export function confirmCreation(options: CreationConfirmation): Promise<boolean> {
  // Never queue a second paid action behind a confirmation the user has not seen yet.
  if (current.value) return Promise.reject(new Error(t('请先处理当前创作确认。')))
  current.value = options
  return new Promise((resolve, reject) => { settle = resolve; interrupt = reject })
}

export function answerCreationConfirmation(accepted: boolean) {
  const resolve = settle
  current.value = null; settle = undefined; interrupt = undefined
  resolve?.(accepted)
}

export function interruptCreationConfirmation() {
  const reject = interrupt
  current.value = null; settle = undefined; interrupt = undefined
  // Navigation or account changes are not a user cancellation and never approve a charge.
  reject?.(new Error(t('创作确认已中断，请返回作品后重新确认。')))
}
