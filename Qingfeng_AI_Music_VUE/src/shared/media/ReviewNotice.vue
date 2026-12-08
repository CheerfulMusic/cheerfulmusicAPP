<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from 'vue'
import { t } from '../i18n'
import { clearReviewToast, reviewToast, showReviewToast, type ReviewPresentation } from './review-feedback'

const props = defineProps<{
  label: string; scope: string; status?: string; id?: string; message?: string; note?: string | null;
  error: string; busy: boolean; waiting: boolean; canRetry?: boolean; canAppeal?: boolean;
  presentation: ReviewPresentation; headless?: boolean; editable?: boolean; changeLabel: string; help?: string;
}>()
const emit = defineEmits<{ refresh: []; retry: []; appeal: []; edit: [] }>()
const owner = Symbol('review-toast'), dialogId = useId()
const titleId = `${dialogId}-review-title`, messageId = `${dialogId}-review-message`
const dialog = ref<HTMLDialogElement>()
const opened = ref(false)
const detailState = computed(() => props.error ? '状态待核对' : props.status === 'APPROVED' ? '审核通过'
  : props.status === 'REJECTED' ? '审核未通过' : '审核中')
async function open() {
  opened.value = true
  await nextTick()
  if (opened.value && !dialog.value?.open) dialog.value?.showModal()
}
function close() { if (dialog.value?.open) dialog.value.close(); opened.value = false }
function edit() { close(); emit('edit') }
watch(() => [props.scope, props.status] as const, ([scope, status], [previousScope, previousStatus]) => {
  if (scope !== previousScope) { close(); clearReviewToast(owner); return }
  // Loading a saved approval (including after navigation) is not a new result.
  if (status === 'APPROVED' && previousStatus && previousStatus !== 'APPROVED' && !props.error) {
    showReviewToast(owner, t('{label}审核通过', { label: t(props.label) }))
  }
})
onBeforeUnmount(() => { close(); clearReviewToast(owner) })
defineExpose({ open })
</script>

<template>
  <div v-if="presentation.visible && !headless" class="review-notice" :class="presentation.tone" :aria-busy="busy">
    <span class="review-mark" aria-hidden="true">{{ presentation.tone === 'pending' ? '◷' : 'ⓘ' }}</span>
    <span class="review-summary" role="status" aria-live="polite">{{ presentation.summary }}</span>
    <button v-if="error" type="button" class="review-link" :disabled="busy" @click="emit('refresh')">{{ t(busy ? '正在核对…' : '重试') }}</button>
    <button type="button" class="review-link" :aria-label="t('查看{label}审核详情', { label: t(label) })" @click="open">{{ t(status === 'REJECTED' && !error ? '查看原因' : '查看状态') }} <span aria-hidden="true">›</span></button>
  </div>
  <Teleport to="body">
    <dialog v-if="opened" ref="dialog" class="review-dialog" :aria-labelledby="titleId" :aria-describedby="messageId"
      @cancel.prevent="close" @close="opened = false" @click="($event.target === $event.currentTarget) && close()">
      <template v-if="opened">
        <header class="review-dialog-heading">
          <h2 :id="titleId">{{ t(label) }}</h2>
          <button type="button" class="review-close" :aria-label="t('关闭')" autofocus @click="close">×</button>
        </header>
        <div class="review-dialog-body" :aria-busy="busy">
          <p class="review-detail-state" :class="error ? 'neutral' : status === 'REJECTED' ? 'rejected' : status === 'APPROVED' ? 'approved' : 'pending'">{{ t(detailState) }}</p>
          <p :id="messageId" :role="error ? 'alert' : 'status'">{{ t(error || message || '审核结果会在这里更新。') }}</p>
          <p v-if="error && message" class="review-help">{{ t('上次记录') }}：{{ t(message) }}</p>
          <p v-if="note && !error && note !== message" class="review-note">{{ t('审核说明') }}：{{ note }}</p>
          <p v-if="help && !error" class="review-help">{{ t(help) }}</p>
          <p v-if="waiting" class="review-help">{{ t('审核耗时较长，可稍后刷新查看。') }}</p>
          <details v-if="id" class="review-metadata"><summary>{{ t('审核信息') }}</summary><p>{{ t('审核编号') }}：{{ id }}</p></details>
        </div>
        <footer class="review-dialog-actions">
          <button v-if="canRetry" type="button" :disabled="busy" @click="emit('retry')">{{ t('重试审核') }}</button>
          <button v-if="canAppeal" type="button" :disabled="busy" @click="emit('appeal')">{{ t('申请人工复核') }}</button>
          <button v-if="status !== 'APPROVED' || error" type="button" :disabled="busy" @click="emit('refresh')">{{ t(busy ? '正在核对…' : '刷新审核状态') }}</button>
          <button type="button" @click="close">{{ t('关闭') }}</button>
          <button v-if="editable && status === 'REJECTED' && !error" type="button" class="review-primary" :disabled="busy" @click="edit">{{ t(changeLabel) }}</button>
        </footer>
      </template>
    </dialog>
    <div v-if="reviewToast?.owner === owner" class="review-toast" role="status" aria-live="polite">
      <span aria-hidden="true">✓</span><span>{{ reviewToast.message }}</span>
      <button type="button" :aria-label="t('关闭')" @click="clearReviewToast(owner)">×</button>
    </div>
  </Teleport>
</template>

<style scoped>
.review-notice { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 10px; min-height: 44px; margin: 10px 0; padding: 0 12px; border: 1px solid #eddee2; border-radius: 10px; background: #fffafb; color: #75646a; font-size: 13px; overflow-wrap: anywhere; }
.review-summary { flex: 1; min-width: 100px; }
.review-notice.rejected { color: #a93624; border-color: #f1d9d3; background: #fff8f5; }
.review-notice.pending { color: #79632f; }
.review-mark { flex: none; font-size: 16px; }
.review-link { min-height: 44px; padding: 6px 0; border: 0; background: none; color: inherit; font: inherit; cursor: pointer; text-align: left; }
.review-link span { margin-left: 5px; }
.review-notice button:disabled, .review-dialog button:disabled { opacity: .55; cursor: wait; }
.review-notice button:focus-visible, .review-dialog button:focus-visible, .review-dialog summary:focus-visible { outline: 2px solid #d83925; outline-offset: 3px; }
.review-dialog { box-sizing: border-box; width: min(480px, calc(100vw - 32px)); max-height: 85dvh; overflow: auto; padding: 0; border: 1px solid #eddee2; border-radius: 20px; background: #fffafb; color: #302526; box-shadow: 0 16px 60px #452a3824; }
.review-dialog::backdrop { background: #21121d66; }
.review-dialog-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 16px 20px 0; }
.review-dialog-heading h2 { margin: 0; font-size: 21px; line-height: 1.4; }
.review-close { flex: none; width: 44px; height: 44px; padding: 0; border: 0; background: none; color: #89747b; font: inherit; font-size: 26px; cursor: pointer; }
.review-dialog-body { padding: 0 24px 20px; font-size: 14px; line-height: 1.7; overflow-wrap: anywhere; }
.review-dialog-body p { margin: 12px 0 0; }
.review-detail-state { font-weight: 650; }
.review-detail-state.rejected { color: #a93624; }
.review-detail-state.approved { color: #326348; }
.review-detail-state.pending { color: #79632f; }
.review-detail-state.neutral, .review-help, .review-note { color: #75646a; }
.review-metadata { margin-top: 20px; padding-top: 12px; border-top: 1px solid #eddee2; color: #817078; font-size: 12px; }
.review-metadata summary { cursor: pointer; width: fit-content; padding-block: 4px; }
.review-dialog-actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; padding: 14px 20px max(16px, env(safe-area-inset-bottom)); border-top: 1px solid #eddee2; }
.review-dialog-actions button { min-height: 44px; padding: 9px 15px; border: 1px solid #e7d6dc; border-radius: 24px; background: #fff; color: #574249; font: inherit; font-size: 13px; cursor: pointer; }
.review-dialog-actions .review-primary { border-color: #e9432d; background: #ef452f; color: #fff; }
.review-toast { position: fixed; z-index: 10010; top: 88px; right: max(16px, env(safe-area-inset-right)); display: flex; align-items: center; gap: 10px; box-sizing: border-box; max-width: min(400px, calc(100vw - 32px)); padding: 8px 10px 8px 16px; border: 1px solid #d4e5da; border-radius: 12px; background: #fff; color: #326348; box-shadow: 0 8px 24px #33212b14; font-size: 14px; }
.review-toast button { flex: none; width: 32px; height: 32px; border: 0; background: none; color: #75646a; font: inherit; font-size: 22px; cursor: pointer; }
@media (max-width: 600px) {
  .review-dialog { width: calc(100vw - 24px); margin: auto 12px max(12px, env(safe-area-inset-bottom)); max-height: 80dvh; }
  .review-dialog-heading { padding: 12px 16px 0; }
  .review-dialog-body { padding: 0 20px 20px; }
  .review-dialog-actions { padding-inline: 16px; }
  .review-toast { top: 76px; right: 12px; max-width: calc(100vw - 24px); }
}
</style>
