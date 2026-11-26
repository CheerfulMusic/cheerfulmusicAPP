<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { CarouselBanner, OperationsClient, Ref } from './model'

const props = defineProps<{ client: OperationsClient; reference: Ref; title: string }>()
const emit = defineEmits<{ close: []; apply: [CarouselBanner | null]; expired: [] }>()
const dialog = ref<HTMLDialogElement>()
const banner = props.reference.banner
const devices = { desktopImage: '桌面横幅', mobileImage: '手机横幅' } as const
type Device = keyof typeof devices
const images = ref<Record<Device, string | null>>({
  desktopImage: banner?.desktopImage ?? null, mobileImage: banner?.mobileImage ?? null,
})
const jump = ref<'' | 'SONG' | 'URL'>(banner?.jump ?? '')
const url = ref(banner?.url ?? '')
const beijing = (at?: string | null) => at ? new Date(Date.parse(at) + 8 * 3_600_000).toISOString().slice(0, 16) : ''
const starts = ref(beijing(banner?.startsAt))
const ends = ref(beijing(banner?.endsAt))
const busy = ref<Device>()
const error = ref('')

async function upload(device: Device, event: Event) {
  if (busy.value) return
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  input.value = ''
  if (file.size > 5 * 1024 * 1024) { error.value = '图片不能超过 5 MB。'; return }
  busy.value = device
  error.value = ''
  try { images.value[device] = await props.client.uploadCarouselImage(file) }
  catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else error.value = cause instanceof Error ? cause.message : '上传失败，请重试。'
  } finally { busy.value = undefined }
}

function instant(value: string, existing?: string | null) {
  if (!value) return null
  return existing && value === beijing(existing) ? existing : new Date(value + '+08:00').toISOString()
}

function apply() {
  if (busy.value) return
  const startsAt = instant(starts.value, banner?.startsAt)
  const endsAt = instant(ends.value, banner?.endsAt)
  if (startsAt && endsAt && Date.parse(endsAt) <= Date.parse(startsAt)) {
    error.value = '结束时间须晚于开始时间。'
    return
  }
  if (jump.value === 'URL' && !/^https:\/\/[^/]|^\/(?!\/)/i.test(url.value)) {
    error.value = '请输入如 /discover 的站内路径，或以 https:// 开头的链接。'
    return
  }
  const bannerSettings: CarouselBanner = {
    ...images.value, jump: jump.value || null, url: jump.value === 'URL' ? url.value : null, startsAt, endsAt,
  }
  emit('apply', Object.values(bannerSettings).some(Boolean) ? bannerSettings : null)
}

onMounted(() => dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="picker banner-editor" @close="emit('close')" @cancel.prevent="!busy && dialog?.close()">
    <div class="panel-head"><div><h2>轮播横幅设置</h2><p class="quiet">{{ title }}</p></div>
      <button type="button" class="plain" :disabled="!!busy" @click="dialog?.close()">关闭</button>
    </div>
    <form class="banner-form" @submit.prevent="apply">
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div class="banner-images">
        <section v-for="(label, device) in devices" :key="device">
          <h3>{{ label }}</h3>
          <div class="banner-image" :class="{ compact: device === 'mobileImage' }">
            <img v-if="images[device] || (device === 'mobileImage' && images.desktopImage)"
              :src="client.carouselImageUrl(images[device] ?? images.desktopImage!)" :alt="label + '预览'">
            <span v-else class="quiet">沿用现有横幅或歌曲封面</span>
          </div>
          <label class="banner-upload">
            <span>{{ busy === device ? '正在上传…' : '选择图片' }}</span>
            <input type="file" accept="image/jpeg,image/png" :aria-label="label" :disabled="!!busy" @change="upload(device, $event)">
          </label>
          <button v-if="images[device]" type="button" class="plain link" :disabled="!!busy" @click="images[device] = null">移除{{ label }}</button>
        </section>
      </div>
      <p class="quiet">支持 JPG、PNG，单张最大 5 MB。未上传手机横幅时可使用桌面横幅。</p>
      <label class="field">点击横幅
        <select v-model="jump" :disabled="!!busy">
          <option value="">无跳转</option>
          <option value="SONG" :disabled="reference.source !== 'PUBLIC_RELEASE'">打开歌曲详情</option>
          <option value="URL">打开自定义链接</option>
        </select>
      </label>
      <label v-if="jump === 'URL'" class="field">跳转链接
        <input v-model.trim="url" required maxlength="500" placeholder="/discover 或 https://…" :disabled="!!busy">
      </label>
      <div class="banner-dates">
        <label class="field">开始时间（北京时间）<input v-model="starts" type="datetime-local" :disabled="!!busy"></label>
        <label class="field">结束时间（北京时间）<input v-model="ends" type="datetime-local" :disabled="!!busy"></label>
      </div>
      <p class="quiet">留空开始时间，发布后立即展示。留空结束时间，持续展示。</p>
      <div class="actions"><button type="button" class="button" :disabled="!!busy" @click="dialog?.close()">取消</button>
        <button type="submit" class="button primary" :disabled="!!busy">应用到草稿</button></div>
    </form>
  </dialog>
</template>

<style scoped>
.banner-editor { width: min(720px, calc(100vw - 24px)); }
.banner-form { display: grid; gap: 13px; padding: 16px 18px 20px; }
.banner-images, .banner-dates { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.banner-image { display: grid; place-items: center; overflow: hidden; aspect-ratio: 3 / 1; margin: 6px 0; background: #f2efe9; border-radius: 6px; }
.banner-image.compact { aspect-ratio: 2 / 1; max-width: 230px; }
.banner-image img { width: 100%; height: 100%; object-fit: cover; }
.banner-upload { display: grid; gap: 3px; font-size: .85rem; }
.banner-upload input { width: 100%; }
.banner-form > .actions { justify-content: flex-end; }
@media (max-width: 535px) { .banner-images, .banner-dates { grid-template-columns: 1fr; } }
</style>
