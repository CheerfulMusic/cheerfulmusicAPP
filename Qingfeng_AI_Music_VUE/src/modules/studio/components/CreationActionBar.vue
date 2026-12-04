<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'

defineOptions({ inheritAttrs: false })
withDefaults(defineProps<{ note?: string; fixed?: boolean }>(), { note: '', fixed: true })
const editing = ref(false)
let alive = true
function updateEditing() {
  if (!alive) return
  const target = document.activeElement
  editing.value = target instanceof HTMLTextAreaElement || target instanceof HTMLElement &&
    (target.isContentEditable || target instanceof HTMLInputElement &&
      !['button', 'submit', 'checkbox', 'radio', 'file', 'range', 'color', 'hidden'].includes(target.type))
}
function afterBlur() { queueMicrotask(updateEditing) }
onMounted(() => {
  updateEditing()
  document.addEventListener('focusin', updateEditing)
  document.addEventListener('focusout', afterBlur)
})
onBeforeUnmount(() => {
  alive = false
  document.removeEventListener('focusin', updateEditing)
  document.removeEventListener('focusout', afterBlur)
})
</script>

<template>
  <div class="studio-submit-anchor" :class="{ 'is-editing': editing, 'is-inline': !fixed }">
    <div class="studio-submit-bar" v-bind="$attrs">
      <slot />
      <div class="studio-submit-cost">
        <slot name="cost" />
        <small v-if="note" class="studio-submit-note">{{ note }}</small>
      </div>
    </div>
  </div>
</template>

<style scoped>
.studio-submit-anchor,.studio-submit-cost { display:contents; }
.studio-submit-note,.studio-mobile-cost { display:none; }
@media(max-width:600px) {
  .studio-submit-anchor { display:block; min-height:calc(76px + env(safe-area-inset-bottom,0px)); }
  .studio-submit-anchor .studio-submit-bar {
    box-sizing:border-box; position:fixed; z-index:55; inset:auto 0 var(--player-clearance,0px);
    transform:none; display:grid; grid-template-columns:minmax(0,1fr) minmax(0,1.3fr);
    align-items:center; gap:12px; width:100%; max-width:none; min-height:76px;
    margin:0; padding:12px 16px calc(12px + env(safe-area-inset-bottom,0px));
    border:0; border-top:1px solid #efdee3; border-radius:0;
    background:#fffdfd; box-shadow:0 -4px 18px #59323908; backdrop-filter:none;
  }
  .studio-submit-anchor .studio-submit-cost { display:flex; flex-direction:column; gap:3px; min-width:0; order:0; text-align:left; }
  .studio-submit-anchor .studio-submit-note { display:block; margin:0; color:#83747c; font-size:11px; line-height:1.35; text-align:left; }
  .studio-submit-anchor .studio-submit-bar :deep(> button) {
    box-sizing:border-box; order:1; display:inline-flex; align-items:center; justify-content:center; gap:10px;
    width:100%; min-width:0; max-width:none; min-height:48px; margin:0; padding:10px 12px;
    border:0; border-radius:999px; background:linear-gradient(110deg,#ff7046,#ff3038);
    color:#fff; font-size:16px; font-weight:700; line-height:1.3; white-space:nowrap;
    overflow-wrap:normal; word-break:normal; box-shadow:none;
  }
  .studio-submit-anchor .studio-submit-bar :deep(> button svg) { width:19px; height:19px; flex:none; }
  .studio-submit-anchor :deep(.credit-cost) { width:100%; min-width:0; }
  .studio-submit-anchor :deep(.credit-cost-trigger) { padding:0; min-height:24px; font-size:14px; line-height:1.4; text-align:left; }
  /* The full quote stays in the accessible label and the expandable cost rules. */
  .studio-submit-anchor :deep(.credit-cost-text) { display:-webkit-box; -webkit-box-orient:vertical; -webkit-line-clamp:2; overflow:hidden; white-space:normal; }
  .studio-submit-anchor :deep(.credit-cost-icon) { display:none; }
  .studio-submit-anchor :deep(.credit-cost) { position:static; }
  .studio-submit-anchor :deep(.credit-rule) {
    position:absolute; left:16px; right:16px; top:auto; bottom:calc(100% + 8px);
    width:auto; max-width:none; max-height:55dvh; overflow:auto; margin:0; transform:none;
    box-sizing:border-box; background:#fffdfd; box-shadow:0 -4px 18px #59323912;
  }
  .studio-submit-anchor :deep(.studio-desktop-cost),.studio-submit-anchor :deep(.studio-desktop-label) { display:none; }
  .studio-submit-anchor :deep(.studio-mobile-cost),.studio-submit-anchor :deep(.studio-mobile-label) { display:inline; }
  .studio-submit-anchor :deep(.studio-mobile-cost) { color:#302b30; font-size:14px; line-height:1.4; }
  .studio-submit-anchor :deep(.studio-mobile-cost strong) { color:#e94629; font-size:19px; }
  .studio-submit-anchor.is-editing,.studio-submit-anchor.is-inline { min-height:0; }
  .studio-submit-anchor.is-editing .studio-submit-bar,.studio-submit-anchor.is-inline .studio-submit-bar {
    position:static; margin:18px 0 6px; padding:12px 0; border:0; background:transparent; box-shadow:none;
  }
  .studio-submit-anchor.is-inline :deep(.credit-rule) {
    position:static; width:100%; margin-top:8px; box-shadow:none;
  }
}
@media(min-width:601px) { .studio-submit-anchor :deep(.studio-mobile-cost),.studio-submit-anchor :deep(.studio-mobile-label) { display:none; } }
@media(max-width:360px) {
  .studio-submit-anchor .studio-submit-bar { gap:8px; padding-inline:12px; }
  .studio-submit-anchor .studio-submit-bar :deep(> button) { font-size:14px; padding-inline:8px; gap:6px; }
  .studio-submit-anchor :deep(.credit-cost-trigger),.studio-submit-anchor :deep(.studio-mobile-cost) { font-size:12px; }
  .studio-submit-anchor .studio-submit-note { font-size:10px; }
}
</style>
