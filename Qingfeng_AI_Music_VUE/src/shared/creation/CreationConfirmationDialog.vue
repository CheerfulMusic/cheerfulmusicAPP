<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { t } from '../i18n'
import { creationConfirmation as offer, answerCreationConfirmation, interruptCreationConfirmation } from './confirmation'

const dialog = ref<HTMLDialogElement>()
const cancelButton = ref<HTMLButtonElement>()
const fallback = ref(false)
let previousFocus: HTMLElement | null = null
watch(offer, async value => {
  document.documentElement.classList.toggle('creation-confirmation-open', Boolean(value))
  if (value) previousFocus = document.activeElement as HTMLElement | null
  await nextTick()
  if (!dialog.value) return
  if (value && offer.value === value) {
    fallback.value = typeof dialog.value.showModal !== 'function'
    if (!dialog.value.open) {
      if (!fallback.value) dialog.value.showModal()
      else dialog.value.setAttribute('open', '')
    }
    cancelButton.value?.focus()
  } else if (!offer.value) {
    if (typeof dialog.value.close === 'function') dialog.value.close()
    else dialog.value.removeAttribute('open')
    if (previousFocus?.isConnected) previousFocus.focus()
  }
}, { immediate: true })
function trapFocus(event: KeyboardEvent) {
  if (event.key === 'Escape') { event.preventDefault(); answerCreationConfirmation(false); return }
  if (event.key !== 'Tab' || !dialog.value) return
  const buttons = Array.from(dialog.value.querySelectorAll<HTMLButtonElement>('button'))
  const target = event.shiftKey ? buttons.at(-1) : buttons[0]
  if (document.activeElement === (event.shiftKey ? buttons[0] : buttons.at(-1))) {
    event.preventDefault(); target?.focus()
  }
}
onBeforeUnmount(() => { interruptCreationConfirmation(); document.documentElement.classList.remove('creation-confirmation-open') })
</script>

<template>
  <Teleport to="body">
    <div v-if="offer && fallback" class="creation-confirm-backdrop" aria-hidden="true" />
    <dialog ref="dialog" class="creation-confirmation-dialog" aria-labelledby="creation-confirm-title"
      aria-describedby="creation-confirm-message" aria-modal="true"
      @cancel.prevent="answerCreationConfirmation(false)" @keydown="trapFocus">
      <template v-if="offer">
        <h2 id="creation-confirm-title">{{ offer.title }}</h2>
        <p id="creation-confirm-message">{{ offer.message }}</p>
        <dl v-if="offer.items" class="creation-confirm-items">
          <div v-for="item in offer.items" :key="item.label"><dt>{{ item.label }}</dt><dd>{{ item.cost }} {{ t('积分') }}</dd></div>
        </dl>
        <p v-if="offer.total !== undefined" class="creation-confirm-total">{{ t('本次合计') }} <strong>{{ offer.total }} {{ t('积分') }}</strong></p>
        <div class="creation-confirm-actions">
          <button ref="cancelButton" type="button" class="button secondary" @click="answerCreationConfirmation(false)">{{ t('暂不生成') }}</button>
          <button type="button" class="button" @click="answerCreationConfirmation(true)">{{ offer.confirmLabel }}</button>
        </div>
      </template>
    </dialog>
  </Teleport>
</template>

<style scoped>
:global(html.creation-confirmation-open) { overflow:hidden; }
.creation-confirm-backdrop { position:fixed; inset:0; z-index:11999; background:#211a1980; }
.creation-confirmation-dialog:not([open]) { display:none; }
.creation-confirmation-dialog[open] { display:block; }
.creation-confirmation-dialog { box-sizing:border-box; position:fixed; z-index:12000; inset:0; margin:auto; width:min(440px,calc(100% - 32px)); max-width:100%; max-height:calc(100vh - 32px); max-height:calc(100dvh - 32px); overflow:auto; padding:28px; border:1px solid #efdddd; border-radius:24px; background:#fffafa; color:#30282b; box-shadow:0 20px 70px #30282b26; }
.creation-confirmation-dialog::backdrop { background:#211a1980; }
.creation-confirmation-dialog h2 { margin:0 0 12px; font-size:22px; line-height:1.4; }
.creation-confirmation-dialog p { line-height:1.65; white-space:pre-line; }
#creation-confirm-message { color:#796c69; margin:0 0 20px; }
.creation-confirm-items { margin:0; }
.creation-confirm-items > div,.creation-confirm-total { display:flex; justify-content:space-between; gap:16px; }
.creation-confirm-items > div { margin-block:10px; }
.creation-confirm-items dd { margin:0; white-space:nowrap; font-variant-numeric:tabular-nums; }
.creation-confirm-total { border-top:1px solid #efdddd; padding-top:16px; }
.creation-confirm-total strong { white-space:nowrap; color:#bf3425; }
.creation-confirm-actions { display:flex; gap:12px; margin-top:24px; }
.creation-confirm-actions button { box-sizing:border-box; flex:1; min-height:48px; padding:12px 16px; border:1px solid #ff432e; border-radius:999px; background:#ff432e; color:#fff; font:inherit; font-weight:650; white-space:normal; cursor:pointer; }
.creation-confirm-actions .secondary { background:#fffafa; border-color:#e8d0d0; color:#725b61; }
.creation-confirm-actions button:focus-visible { outline:2px solid #bf3425; outline-offset:3px; }
@media(max-width:600px) {
  .creation-confirmation-dialog { inset:auto 0 0; width:100%; max-height:85vh; max-height:85dvh; margin:0; padding:24px 20px max(24px,env(safe-area-inset-bottom)); border-radius:24px 24px 0 0; }
}
</style>
