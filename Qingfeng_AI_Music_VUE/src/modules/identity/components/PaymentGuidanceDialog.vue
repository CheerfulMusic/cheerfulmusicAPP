<script setup lang="ts">
import { nextTick, ref, shallowRef, watch } from 'vue'

const props = defineProps<{ title: string; closeLabel: string; busy?: boolean }>()
const anchor = ref<HTMLElement>()
const panel = ref<HTMLElement>()
const target = shallowRef<HTMLElement | string>('body')
const opened = ref(false)
let previousFocus: HTMLElement | null = null

async function open() {
  if (opened.value) return
  const containingDialog = anchor.value?.closest<HTMLElement>('dialog[open]')
  target.value = containingDialog ?? 'body'
  previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  opened.value = true
  await nextTick()
  panel.value?.focus({ preventScroll: true })
}

async function close() {
  if (!opened.value) return
  const restore = previousFocus
  opened.value = false
  await nextTick()
  if (!opened.value && restore?.isConnected) restore.focus({ preventScroll: true })
}

function handleKeys(event: KeyboardEvent) {
  if (event.key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    if (!props.busy) void close()
  }
  if (event.key !== 'Tab' || !panel.value) return
  const buttons = [...panel.value.querySelectorAll<HTMLButtonElement>('button:not(:disabled)')]
  const active = document.activeElement
  const first = buttons[0], last = buttons.at(-1)
  if (!buttons.length || active === panel.value || active === (event.shiftKey ? first : last)) {
    event.preventDefault()
    const next = event.shiftKey ? last : first
    next?.focus()
  }
}

watch(() => props.busy, async () => {
  await nextTick()
  if (opened.value && !panel.value?.contains(document.activeElement)) panel.value?.focus({ preventScroll: true })
})
defineExpose({ open, close })
</script>

<template>
  <span ref="anchor" hidden />
  <Teleport v-if="opened" :to="target">
    <div class="payment-guidance-layer" @keydown="handleKeys">
      <section ref="panel" class="payment-guidance" role="dialog" aria-modal="true" tabindex="-1"
        :aria-label="title" :aria-busy="busy" data-testid="payment-guidance">
        <h2>{{ title }}</h2>
        <slot />
        <button type="button" class="dismiss" :disabled="busy" @click="close">{{ closeLabel }}</button>
      </section>
    </div>
  </Teleport>
</template>

<style scoped>
.payment-guidance-layer{position:fixed;inset:0;z-index:1100;display:grid;place-items:center;padding:16px;background:#32211c70}
.payment-guidance{box-sizing:border-box;width:min(460px,100%);max-height:calc(100dvh - 32px);overflow:auto;overscroll-behavior:contain;border:1px solid #ecd8cd;border-radius:20px;padding:24px;background:#fffaf6;color:#342520;box-shadow:0 24px 80px #3f211e38}
h2{font-size:20px;margin:0 0 12px}
.payment-guidance :slotted(p){font-size:14px;line-height:1.6;margin:0 0 12px;overflow-wrap:anywhere}
.payment-guidance :slotted(button),.dismiss{display:block;width:100%;min-height:44px;margin-top:8px;padding:9px 12px;border-radius:10px;border:1px solid #dac5ba;background:white;color:#342520;font:inherit;cursor:pointer}
.payment-guidance :slotted(button[aria-pressed=true]){border-color:#ab372a;background:#fff0ea}
.payment-guidance :slotted(button.primary){background:#ab372a;border-color:#ab372a;color:white}
.payment-guidance :slotted(button:disabled),.dismiss:disabled{opacity:.55;cursor:wait}
.dismiss{background:transparent;border-color:transparent}
</style>
