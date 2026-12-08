<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, shallowRef, watch, type Component } from 'vue'
import { useRoute } from 'vue-router'
import { t } from '../../../shared/i18n'
import { hideLoginDialog, loginDialogGoogleLink, loginDialogOpen } from '../../../shared/identity/login-dialog'

const modal = shallowRef<Component>()
const pendingDialog = ref<HTMLDialogElement>()
const closeButton = ref<HTMLButtonElement>()
const loading = ref(false)
const failed = ref(false)
let opener: HTMLElement | null = null
let active = true
let handingOff = false
let timeout: ReturnType<typeof setTimeout> | undefined

function restoreFocus() { if (opener?.isConnected) opener.focus() }
function closePending() {
  if (handingOff) return
  hideLoginDialog()
  if (pendingDialog.value?.open) pendingDialog.value.close()
  restoreFocus()
}

async function load() {
  if (loading.value) return
  loading.value = true
  failed.value = false
  try {
    const component = await Promise.race([
      import('./LoginModal.vue'),
      new Promise<never>((_, reject) => { timeout = setTimeout(() => reject(new Error('Login load timed out')), 15000) }),
    ])
    if (!active) return
    // Keep the real modal mounted after first use: it owns close cleanup and SMS cooldowns.
    handingOff = true
    if (pendingDialog.value?.open) {
      pendingDialog.value.close()
      restoreFocus()
    }
    modal.value = component.default
  } catch {
    if (active) failed.value = true
  } finally {
    clearTimeout(timeout)
    loading.value = false
  }
}

watch(loginDialogOpen, async open => {
  if (modal.value) return
  if (!open) { if (pendingDialog.value?.open) closePending(); return }
  opener = document.activeElement instanceof HTMLElement ? document.activeElement : null
  await nextTick()
  if (!active || !loginDialogOpen.value || modal.value) return
  pendingDialog.value?.showModal()
  closeButton.value?.focus()
  if (!failed.value) void load()
}, { immediate: true })
const route = useRoute()
watch(() => route.fullPath, () => { if (!modal.value && loginDialogOpen.value) closePending() })
function reload() { window.location.reload() }
onBeforeUnmount(() => {
  active = false
  handingOff = true
  clearTimeout(timeout)
  if (!modal.value && loginDialogOpen.value) hideLoginDialog()
  if (pendingDialog.value?.open) { pendingDialog.value.close(); restoreFocus() }
})
</script>

<template>
  <component :is="modal" v-if="modal" />
  <dialog v-else ref="pendingDialog" class="login-loader" aria-labelledby="login-loader-title"
    @cancel.prevent="closePending" @close="closePending" @click.self="closePending">
    <button ref="closeButton" type="button" class="loader-close" :aria-label="t('关闭')" @click="closePending">×</button>
    <h2 id="login-loader-title">{{ t(loginDialogGoogleLink ? '绑定 Google 账号' : '登录/注册') }}</h2>
    <p role="status">{{ failed ? t('登录暂时无法加载。请先保存当前内容，再重新加载页面。') : t('正在加载登录…') }}</p>
    <!-- Some browsers retain failed module graphs, so recovery uses an explicit page reload. -->
    <button v-if="failed" type="button" class="loader-reload" @click="reload">{{ t('重新加载') }}</button>
  </dialog>
</template>

<style scoped>
.login-loader{width:min(360px,calc(100vw - 32px));box-sizing:border-box;border:1px solid #f6ddd6;border-radius:20px;padding:30px;background:#fff;color:#302621;box-shadow:0 20px 70px #30262126}
.login-loader::backdrop{background:#20171366}
.login-loader h2{margin:0 28px 18px 0;font-size:22px}
.login-loader p{margin:0;color:#786b65;line-height:1.6}
.loader-close{position:absolute;right:14px;top:12px;width:36px;height:36px;border:0;border-radius:50%;background:transparent;color:#786b65;font-size:28px;cursor:pointer}
.loader-reload{margin-top:20px;min-height:44px;padding:8px 24px;border:1px solid #ff8771;border-radius:12px;background:#fff1ed;color:#b73525;font:inherit;cursor:pointer}
.loader-close:focus-visible,.loader-reload:focus-visible{outline:2px solid #ff634d;outline-offset:3px}
</style>
