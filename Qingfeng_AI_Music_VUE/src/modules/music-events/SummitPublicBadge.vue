<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { requestJson } from '../../shared/http/api-client'
import { t } from '../../shared/i18n'
import type { CertificateArtwork } from './certificate'
import SummitCertificate from './SummitCertificate.vue'
import NavIcon from '../../shared/ui/NavIcon.vue'
const props = defineProps<{ artistId: string }>()
const certificate = ref<CertificateArtwork>()
const dialog = ref<HTMLDialogElement>()
let turn = 0
watch(() => props.artistId, async id => {
  const request = ++turn
  certificate.value = undefined
  dialog.value?.close()
  if (!id) return
  try {
    const result = await requestJson<{ certificate: CertificateArtwork | null }>('public/artists/' + encodeURIComponent(id) + '/summit-certificate')
    if (request === turn) certificate.value = result.certificate ?? undefined
  } catch { /* Music stays available when honors cannot be read. */ }
}, { immediate: true })
onBeforeUnmount(() => { turn++; dialog.value?.close() })
</script>
<template>
  <div v-if="certificate" class="public-summit-badge">
    <button class="badge-pin" type="button" @click="dialog?.showModal()">
      <img :src="'/brand/favicon-symbol-96.png'" alt=""> {{ t('纽约峰会创作勋章') }} <NavIcon name="chevron-right" />
    </button>
    <dialog ref="dialog" class="honor-dialog" :aria-label="t('音乐创作者纪念证书')">
      <button class="text-button honor-close" type="button" @click="dialog?.close()">{{ t('关闭') }}</button>
      <SummitCertificate :certificate="certificate" />
    </dialog>
  </div>
</template>
<style scoped>
.public-summit-badge { margin-top:12px; }
.badge-pin { display:inline-flex; align-items:center; gap:7px; padding:5px 11px 5px 6px; border:1px solid #efcfc4; background:#fff6ee; color:#3c302a; border-radius:25px; min-height:36px; font-size:13px; font-weight:650; cursor:pointer; }
.badge-pin img { width:23px; height:23px; padding:4px; background:linear-gradient(135deg,#fffdf5,#d2d2cb); border:1px solid #b8b5ac; border-radius:50%; }
.badge-pin :deep(svg) { width:14px; height:14px; }
.honor-dialog { width:min(460px,calc(100% - 24px)); max-height:94svh; overflow:auto; padding:12px; border:1px solid #e4e2de; border-radius:16px; background:white; }
.honor-dialog::backdrop { background:#211b2288; backdrop-filter:blur(3px); }
.honor-close { display:block; margin-left:auto; min-height:36px; }
</style>
