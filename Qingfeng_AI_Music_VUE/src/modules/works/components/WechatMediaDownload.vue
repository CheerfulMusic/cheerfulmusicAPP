<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { t } from '../../../shared/i18n/index'
import { shareInternationalCard } from '../model/international-song-sharing'
import { videoShareData } from '../model/song-share-video'

const props = defineProps<{ url: string; filename: string; type: 'video/mp4' | 'audio/mp4'; label: string;
  insideWechat: boolean; useAttachment?: boolean }>()
const downloadHref = ref('')
const preparing = ref(false)
const failed = ref(false)
const photoMode = props.type === 'video/mp4' && /iPhone/i.test(navigator.userAgent)
const prepareForPhotos = photoMode && typeof navigator.share === 'function' && typeof navigator.canShare === 'function'
const photoFile = shallowRef<File>()
const photoShareData = computed(() => videoShareData(photoFile.value, '', '', true))
const photoMenuUnavailable = ref(false)
const photosUnavailable = computed(() => !prepareForPhotos || photoMenuUnavailable.value || (!!photoFile.value && !photoShareData.value))
const sharing = ref(false)
let transfer: AbortController | undefined

function reset() {
  transfer?.abort()
  transfer = undefined
  if (downloadHref.value.startsWith('blob:')) URL.revokeObjectURL(downloadHref.value)
  downloadHref.value = ''
  preparing.value = false
  failed.value = false
  photoFile.value = undefined
  photoMenuUnavailable.value = false
  sharing.value = false
}

async function prepare() {
  if (preparing.value) return
  const controller = new AbortController()
  transfer = controller
  preparing.value = true
  failed.value = false
  const timeout = window.setTimeout(() => controller.abort(), 20_000)
  try {
    const response = await fetch(props.url, { credentials: 'same-origin', redirect: 'error', signal: controller.signal })
    if (response.status !== 200 || response.headers.get('content-type')?.split(';')[0].trim() !== props.type) {
      throw new Error('Unexpected media response')
    }
    const bytes = await response.arrayBuffer()
    const length = response.headers.get('content-length')
    if (bytes.byteLength < 12 || new TextDecoder().decode(new Uint8Array(bytes, 4, 4)) !== 'ftyp'
      || (length !== null && !response.headers.has('content-encoding') && bytes.byteLength !== Number(length))) {
      throw new Error('Invalid or incomplete media')
    }
    if (controller.signal.aborted) throw new Error('Media transfer aborted')
    if (transfer !== controller) return
    if (photoMode) photoFile.value = new File([bytes], props.filename, { type: props.type })
    else downloadHref.value = props.useAttachment ? props.url : URL.createObjectURL(new Blob([bytes], { type: props.type }))
  } catch {
    if (transfer === controller) failed.value = true
  } finally {
    window.clearTimeout(timeout)
    if (transfer === controller) preparing.value = false
  }
}

async function saveToPhotos() {
  const data = photoShareData.value
  if (!data || sharing.value || photoMenuUnavailable.value) return
  const file = photoFile.value
  sharing.value = true
  const result = await shareInternationalCard(data)
  if (file !== photoFile.value) return
  photoMenuUnavailable.value = result === 'unavailable'
  sharing.value = false
}

watch(() => props.url, () => {
  reset()
  if (prepareForPhotos || props.useAttachment) void prepare()
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(reset)
</script>

<template>
  <div class="wechat-media-download">
    <button v-if="photoMode" type="button" :disabled="preparing || sharing || photosUnavailable"
      @click="photoShareData ? saveToPhotos() : prepare()">{{ t(label) }}</button>
    <a v-else-if="downloadHref" :href="downloadHref" :download="useAttachment ? undefined : filename">
      {{ useAttachment ? t(label) : t('{action}（文件已就绪）', { action: t(label) }) }}
    </a>
    <button v-else type="button" :disabled="preparing" @click="prepare">{{ t(useAttachment && failed ? '重试' : label) }}</button>
    <p v-if="preparing" role="status">{{ t('正在准备下载文件…') }}</p>
    <p v-else-if="failed" role="status">{{ t(insideWechat
      ? '文件下载失败。请从微信右上角菜单在 Safari 打开此页后重试。'
      : '文件下载失败，请重试。') }}</p>
    <p v-else-if="photoMode && photosUnavailable" role="status">
      {{ t('微信无法打开相册保存菜单。请从微信右上角菜单在 Safari 打开此页。') }}
    </p>
    <p v-else-if="photoShareData">{{ t('在系统分享菜单里选择「保存视频」，即可存到相册。') }}</p>
    <p v-else-if="downloadHref" role="status">{{ t(insideWechat
      ? '文件已准备好。如果微信无法保存，请从右上角菜单在 Safari 打开此页。'
      : '文件已准备好。点击上方按钮保存到「文件」。') }}</p>
  </div>
</template>

<style scoped>
.wechat-media-download :is(button, a) { display: inline-block; }
</style>
