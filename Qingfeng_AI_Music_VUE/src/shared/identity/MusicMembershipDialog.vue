<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { t } from '../i18n'
import { musicAccessNotice } from './music-membership'

const dialog = ref<HTMLDialogElement>()
onMounted(() => dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="music-membership-dialog" aria-labelledby="music-access-heading" @close="musicAccessNotice = null">
    <h2 id="music-access-heading">{{ t(musicAccessNotice === 'subscription' ? '需要订阅月会员' : '暂时无法核对会员状态') }}</h2>
    <p v-if="musicAccessNotice === 'subscription'">{{ t('开通月会员后，即可下载歌曲、调整音乐和修改歌词。') }}</p>
    <p v-else>{{ t('请稍后再试。') }}</p>
    <div class="actions">
      <button class="button secondary" type="button" autofocus @click="dialog?.close()">{{ t(musicAccessNotice === 'subscription' ? '稍后再说' : '关闭') }}</button>
      <RouterLink v-if="musicAccessNotice === 'subscription'" class="button primary" to="/recharge" @click="dialog?.close()">{{ t('去订阅') }}</RouterLink>
    </div>
  </dialog>
</template>

<style scoped>
.music-membership-dialog { width: min(420px, calc(100% - 32px)); padding: 24px; border: 1px solid var(--line); border-radius: 16px; color: inherit; }
.music-membership-dialog::backdrop { background: #24171a80; }
.music-membership-dialog h2 { margin: 0; font-size: 1.25rem; }
.music-membership-dialog p { margin: 12px 0 20px; }
</style>
