<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { t } from '../i18n'
import NavIcon from '../ui/NavIcon.vue'
import { creditBalance } from '../identity/credit-balance'
import { creationConfirmation as offer, answerCreationConfirmation, interruptCreationConfirmation } from './confirmation'

const dialog = ref<HTMLDialogElement>()
const fallback = ref(false)
const priced = computed(() => offer.value?.total !== undefined)
const music = computed(() => offer.value?.kind === 'music')
const lyrics = computed(() => offer.value?.kind === 'lyrics')
const free = computed(() => offer.value?.total === 0)
const heading = computed(() => priced.value && music.value ? t('让这首歌，有自己的旋律')
  : priced.value && lyrics.value ? t('准备好写成歌词了吗？') : offer.value?.title)
const description = computed(() => priced.value && music.value ? t('确认后，开始为你的歌词谱曲与演唱。')
  : priced.value && lyrics.value ? t('把你的灵感，写成可以唱的故事。') : offer.value?.message)
const primaryLabel = computed(() => !priced.value ? offer.value?.confirmLabel
  : music.value ? t(free.value ? '免费生成音乐' : '确认并生成音乐')
  : lyrics.value ? t(free.value ? '免费生成歌词' : '确认并生成歌词') : offer.value?.confirmLabel)
const secondaryLabel = computed(() => music.value && priced.value ? t('返回修改') : t('再想一想'))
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
    dialog.value.focus({ preventScroll: true })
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
  if (document.activeElement === dialog.value || document.activeElement === (event.shiftKey ? buttons[0] : buttons.at(-1))) {
    event.preventDefault(); target?.focus()
  }
}
onBeforeUnmount(() => { interruptCreationConfirmation(); document.documentElement.classList.remove('creation-confirmation-open') })
</script>

<template>
  <Teleport to="body">
    <div v-if="offer && fallback" class="creation-confirm-backdrop" aria-hidden="true" />
    <dialog ref="dialog" class="creation-confirmation-dialog" tabindex="-1" aria-labelledby="creation-confirm-title"
      aria-describedby="creation-confirm-message" aria-modal="true"
      @cancel.prevent="answerCreationConfirmation(false)" @keydown="trapFocus">
      <template v-if="offer">
        <div class="creation-confirm-heading">
          <span class="creation-confirm-icon" aria-hidden="true"><NavIcon :name="music ? 'music' : 'pen'" /></span>
          <button type="button" class="creation-confirm-close" :aria-label="t('关闭')" @click="answerCreationConfirmation(false)"><NavIcon name="close" /></button>
        </div>
        <h2 id="creation-confirm-title">{{ heading }}</h2>
        <p id="creation-confirm-message">{{ description }}</p>
        <div v-if="priced" class="creation-confirm-cost">
          <span>{{ t('本次消耗') }}</span>
          <div class="creation-confirm-amount"><p><strong>{{ offer.total }}</strong><span>{{ t('积分') }}</span></p>
            <small v-if="free">{{ t('本次免费') }}</small>
            <small v-else-if="creditBalance !== null">{{ t('当前可用 {balance} 积分', {balance:creditBalance}) }}</small>
          </div>
        </div>
        <dl v-if="offer.items && offer.items.length > 1" class="creation-confirm-items" :aria-label="t('费用明细')">
          <div v-for="item in offer.items" :key="item.label"><dt>{{ item.label }}</dt><dd>{{ item.cost }} {{ t('积分') }}</dd></div>
        </dl>
        <div class="creation-confirm-actions">
          <button type="button" class="creation-confirm-primary" @click="answerCreationConfirmation(true)"><span>{{ primaryLabel }}</span><NavIcon name="arrow" aria-hidden="true" /></button>
          <button type="button" class="creation-confirm-secondary" @click="answerCreationConfirmation(false)">{{ secondaryLabel }}</button>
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
.creation-confirmation-dialog { box-sizing:border-box; position:fixed; z-index:12000; inset:0; margin:auto; width:min(420px,calc(100% - 32px)); max-width:100%; max-height:calc(100vh - 32px); max-height:calc(100dvh - 32px); overflow:auto; padding:26px; border:1px solid #eee7e5; border-radius:24px; background:#fffcfb; color:#242125; box-shadow:0 16px 60px #30282b26; }
.creation-confirmation-dialog::backdrop { background:#211a1980; }
.creation-confirmation-dialog:focus { outline:none; }
.creation-confirm-heading { display:flex; align-items:center; justify-content:space-between; margin-bottom:12px; }
.creation-confirm-icon { display:grid; place-items:center; width:42px; height:42px; border-radius:12px; background:#fff0eb; color:#ff432e; }
.creation-confirm-icon :deep(svg) { width:25px; height:25px; }
.creation-confirmation-dialog button { font-family:inherit; cursor:pointer; }
.creation-confirm-close { display:grid; place-items:center; width:44px; height:44px; margin:-6px -8px 0 0; padding:10px; border:0; border-radius:50%; color:#817b7e; background:transparent; }
.creation-confirm-close :deep(svg) { width:20px; height:20px; }
.creation-confirmation-dialog h2 { margin:0 0 6px; font-size:22px; font-weight:700; line-height:1.4; letter-spacing:-.3px; }
#creation-confirm-message { color:#726b70; margin:0; font-size:14px; line-height:1.65; white-space:pre-line; }
.creation-confirm-cost { display:flex; align-items:center; justify-content:space-between; gap:16px; margin-top:20px; padding-top:16px; border-top:1px solid #eee7e5; }
.creation-confirm-cost > span { color:#726b70; font-size:15px; }
.creation-confirm-amount { min-width:0; text-align:right; }
.creation-confirm-amount p { display:flex; align-items:baseline; justify-content:flex-end; gap:6px; margin:0; line-height:1.1; }
.creation-confirm-amount strong { color:#ff432e; font-size:32px; font-weight:700; font-variant-numeric:tabular-nums; overflow-wrap:anywhere; }
.creation-confirm-amount p > span { color:#726b70; font-size:14px; }
.creation-confirm-amount small { display:block; margin-top:6px; color:#817b7e; font-size:12px; line-height:1.5; }
.creation-confirm-items { display:grid; gap:6px; margin:12px 0 0; font-size:12px; color:#726b70; }
.creation-confirm-items > div { display:flex; justify-content:space-between; gap:16px; }
.creation-confirm-items dd { margin:0; white-space:nowrap; font-variant-numeric:tabular-nums; }
.creation-confirm-actions { display:grid; gap:4px; margin-top:20px; }
.creation-confirm-primary { position:relative; width:100%; box-sizing:border-box; min-height:50px; padding:13px 44px; border:1px solid #ff432e; border-radius:14px; color:#fff; background:#ff432e; font-size:16px; font-weight:650; line-height:1.45; }
.creation-confirm-primary :deep(svg) { position:absolute; right:16px; top:50%; transform:translateY(-50%); width:20px; height:20px; }
.creation-confirm-secondary { justify-self:center; min-width:100px; min-height:40px; padding:8px 16px; border:0; border-radius:8px; background:transparent; color:#726b70; font-size:14px; }
.creation-confirmation-dialog button:focus-visible { outline:2px solid #bf3425; outline-offset:3px; }
.creation-confirm-close:hover,.creation-confirm-secondary:hover { background:#fff0eb; color:#bf3425; }
.creation-confirm-primary:hover { background:#ed3827; }
@media(max-width:600px) {
  .creation-confirmation-dialog { inset:auto 12px max(12px,env(safe-area-inset-bottom)); width:auto; max-height:calc(100vh - 48px); max-height:calc(100dvh - 48px); margin:0; padding:22px 22px 14px; }
}
</style>
