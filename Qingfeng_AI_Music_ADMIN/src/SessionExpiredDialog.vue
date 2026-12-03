<script setup lang="ts">
import { onMounted, ref } from 'vue'
defineProps<{ loading: boolean; error: string }>()
defineEmits<{ resume: [] }>()
const dialog = ref<HTMLDialogElement>()
onMounted(() => dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="session-expired-dialog" aria-labelledby="session-expired-title" @cancel.prevent>
    <h2 id="session-expired-title">登录已过期，请重新登录</h2>
    <p>当前页尚未提交的编辑内容仍保留。请在新标签页登录原账号，再回来继续编辑。</p>
    <p>重新登录完成前，请不要刷新或关闭当前页面。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div class="actions">
      <a class="button primary" href="/api/admin/auth/entry" target="_blank" rel="noopener">在新标签页登录</a>
      <button class="button" :disabled="loading" @click="$emit('resume')">{{ loading ? '正在检查…' : '已登录，继续编辑' }}</button>
    </div>
  </dialog>
</template>

<style scoped>
.session-expired-dialog { max-width: 560px; width: calc(100% - 48px); padding: 28px; border: 1px solid #e5ded7; border-radius: 16px; }
.session-expired-dialog::backdrop { background: rgb(0 0 0 / 40%); }
.session-expired-dialog p { line-height: 1.7; }
.actions { display: flex; flex-wrap: wrap; gap: 12px; margin-top: 24px; }
</style>
