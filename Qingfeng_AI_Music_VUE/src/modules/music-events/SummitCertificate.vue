<script setup lang="ts">
import { computed } from 'vue'
import { t } from '../../shared/i18n'
import { certificateHeight, certificateSvg, certificateWidth, type CertificateArtwork } from './certificate'
const props = defineProps<{ certificate: CertificateArtwork; compact?: boolean }>()
const artwork = computed(() => 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(certificateSvg(props.certificate)))
</script>
<template>
  <div class="certificate-wrap" :class="{ compact }">
    <img class="creator-certificate" :src="artwork" :width="certificateWidth" :height="certificateHeight"
      :alt="t('音乐创作者纪念证书') + ' · ' + certificate.creatorName + (certificate.songTitle ? ' · ' + certificate.songTitle : '')">
  </div>
</template>
<style scoped>
.certificate-wrap { display:grid; justify-items:center; margin:4px 0; }
.creator-certificate { display:block; width:min(100%,40svh); max-width:480px; height:auto; }
.compact .creator-certificate { width:min(100%,180px); }
</style>
