<script setup lang="ts">
import { computed, ref } from 'vue'
import { t } from '../../shared/i18n'
import { certificateHeight, certificateSvg, certificateWidth, type CreatorCertificate } from './certificate'

const props = defineProps<{ certificate: CreatorCertificate; compact?: boolean }>()
const artwork = computed(() => 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(certificateSvg(props.certificate)))
const saving = ref(false)
const error = ref(false)

async function save() {
  if (saving.value) return
  saving.value = true
  error.value = false
  try {
    const image = new Image()
    image.src = artwork.value
    await image.decode()
    const canvas = document.createElement('canvas')
    canvas.width = certificateWidth * 2
    canvas.height = certificateHeight * 2
    const context = canvas.getContext('2d')
    if (!context) throw new Error('Canvas unavailable')
    context.fillStyle = '#fff'
    context.fillRect(0, 0, canvas.width, canvas.height)
    context.drawImage(image, 0, 0, canvas.width, canvas.height)
    const png = await new Promise<Blob | null>(resolve => canvas.toBlob(resolve, 'image/png'))
    if (!png) throw new Error('PNG export unavailable')
    const url = URL.createObjectURL(png)
    const link = document.createElement('a')
    link.href = url
    link.download = props.certificate.number + '.png'
    document.body.append(link)
    link.click()
    link.remove()
    setTimeout(() => URL.revokeObjectURL(url), 60000)
  } catch {
    error.value = true
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="certificate-wrap" :class="{ compact }">
    <img class="creator-certificate" :src="artwork" :width="certificateWidth" :height="certificateHeight"
      :alt="t('音乐创作者纪念证书') + ' · ' + certificate.creatorName + ' · ' + certificate.songTitle">
    <template v-if="!compact">
      <button type="button" class="button certificate-save" :disabled="saving" @click="save">
        {{ t(saving ? '正在保存证书…' : '保存纪念证书') }}
      </button>
      <p v-if="error" role="alert">{{ t('证书保存失败，请重试。') }}</p>
    </template>
  </div>
</template>

<style scoped>
.certificate-wrap { display: grid; justify-items: center; gap: 12px; margin: 12px 0; }
.creator-certificate { display: block; width: min(100%, 40svh); max-width: 480px; height: auto; }
.compact .creator-certificate { width: min(100%, 180px); }
.certificate-save { min-height: 44px; background: #fff; color: #28231f; border: 1px solid #dcd6d2; }
</style>
