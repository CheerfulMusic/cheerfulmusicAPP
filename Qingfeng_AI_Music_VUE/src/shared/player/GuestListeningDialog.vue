<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { t } from '../i18n'
import { showLoginDialog } from '../identity/login-dialog'
import { usePlayer } from './store'
const player = usePlayer(), dialog = ref<HTMLDialogElement>()
let returnFocus: HTMLElement | null = null
watch(() => player.previewPrompt, async open => {
  await nextTick()
  if (!dialog.value) return
  if (open) { returnFocus = document.activeElement as HTMLElement; if (!dialog.value.open) dialog.value.showModal() }
  else if (dialog.value.open) dialog.value.close()
}, { immediate: true })
function close() { player.dismissPreviewPrompt(); returnFocus?.focus?.() }
function login() { player.rememberListeningResume(); close(); showLoginDialog() }
onBeforeUnmount(() => dialog.value?.close())
</script>
<template>
  <dialog ref="dialog" class="guest-listening-dialog" aria-labelledby="guest-listening-title" @cancel.prevent="close" @close="player.dismissPreviewPrompt()">
    <h2 id="guest-listening-title">{{ t('登录或注册，继续听完整歌曲') }}</h2>
    <p>{{ t('已试听这首歌的前 30 秒，登录后即可继续播放。') }}</p>
    <div><button type="button" class="button" @click="login">{{ t('登录 / 注册') }}</button><button type="button" class="button secondary" @click="close">{{ t('暂时不了') }}</button></div>
  </dialog>
</template>
<style scoped>
.guest-listening-dialog{max-width:460px;width:calc(100% - 40px);padding:32px;border:1px solid #efdddd;border-radius:24px;color:#292423;background:#fffafa;box-sizing:border-box}
.guest-listening-dialog::backdrop{background:#211a1966;backdrop-filter:blur(4px)}
.guest-listening-dialog h2{margin:0 0 16px;font-size:24px;line-height:1.4}.guest-listening-dialog p{color:#796c69;line-height:1.7}.guest-listening-dialog div{display:flex;gap:12px;flex-wrap:wrap;margin-top:24px}
</style>
