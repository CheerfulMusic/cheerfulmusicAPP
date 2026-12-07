<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { inheritedHeroArtwork } from '../../Qingfeng_AI_Music_VUE/src/modules/artist/model/discover-hero-artwork'
import { layoutDiff, placementRefKey } from './model'
import type { Layout, PublicationReview, ReleaseEntry } from './model'

const props = defineProps<{
  review: PublicationReview
  before?: Layout
  carousel: boolean
  busy: boolean
  error: string
  imageUrl: (id: string) => string
}>()
const emit = defineEmits<{ close: []; confirm: [confirmEmpty: boolean] }>()
const dialog = ref<HTMLDialogElement>()
const mobile = ref(false)
const guest = ref(false)
const confirmEmpty = ref(false)
const failedImages = ref<string[]>([])
const loadedImages = ref<string[]>([])
const listening = ref<ReleaseEntry>()
const selected = computed(() => guest.value ? props.review.guest : props.review.invited)
const pendingImages = computed(() => (selected.value?.entries ?? []).filter(entry => image(entry)
  && !loadedImages.value.includes(image(entry)!) && !failedImages.value.includes(placementRefKey(entry.ref))).length)
const requiresConfirmation = computed(() => !!(props.review.invited?.empty || props.review.guest?.empty))
const baseItems = computed(() => guest.value ? props.before?.publicItems : props.before?.items)
const changes = computed(() => props.before && baseItems.value && selected.value && !selected.value.fallback
  ? layoutDiff({ enabled: props.before.enabled, items: baseItems.value },
    { enabled: props.review.enabled, items: selected.value.entries.map(entry => entry.ref) })
  : undefined)
const checkedTime = computed(() => new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium',
}).format(new Date(props.review.checkedAt)))

function image(entry: ReleaseEntry) {
  const banner = entry.ref.banner
  const id = mobile.value ? banner?.mobileImage ?? banner?.desktopImage : banner?.desktopImage
  if (id) return props.imageUrl(id)
  if (entry.ref.coverImage) return props.imageUrl(entry.ref.coverImage)
  const artwork = inheritedHeroArtwork[entry.ref.artwork ?? '']
  // Use the bundled copy so preview does not depend on the public media route.
  if (artwork?.fallback) return artwork.fallback
  return (mobile.value ? artwork?.compact : artwork?.desktop) || entry.cover
}

function audioSource(entry: ReleaseEntry) {
  return entry.ref.source === 'UPLOADED' ? '/api/admin/catalog/uploads/' + encodeURIComponent(entry.ref.id) + '/audio' : entry.audio
}

function choosePublic(value: boolean) {
  guest.value = value
  listening.value = undefined
}
let imageDeadline: ReturnType<typeof setTimeout> | undefined
watch([selected, mobile], () => {
  clearTimeout(imageDeadline)
  failedImages.value = []; loadedImages.value = []
  imageDeadline = setTimeout(() => {
    for (const entry of selected.value?.entries ?? []) if (image(entry) && !loadedImages.value.includes(image(entry)!)) imageFailed(entry)
  }, 10000)
}, { immediate: true })
onBeforeUnmount(() => clearTimeout(imageDeadline))
function imageLoaded(entry: ReleaseEntry, event: Event) {
  if (!(event.target instanceof HTMLImageElement) || event.target.naturalWidth < 1) { imageFailed(entry); return }
  failedImages.value = failedImages.value.filter(key => key !== placementRefKey(entry.ref))
  loadedImages.value.push(image(entry)!)
}
function imageFailed(entry: ReleaseEntry) {
  const key = placementRefKey(entry.ref)
  if (!failedImages.value.includes(key)) failedImages.value.push(key)
}

onMounted(() => dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="picker release-review" aria-labelledby="publication-review-title"
    @cancel.prevent="!busy && emit('close')">
    <div class="panel-head">
      <div><h2 id="publication-review-title">{{ review.targetVersion === null ? '发布检查' : '恢复前检查' }}</h2>
        <p class="quiet">{{ review.targetVersion === 0 ? '接管前快照' : review.targetVersion === null ? '当前草稿' : '恢复 v' + review.targetVersion }}
          · {{ checkedTime }}（北京时间）</p></div>
      <button class="plain" :disabled="busy" @click="emit('close')">关闭</button>
    </div>
    <div class="release-review-body">
      <p v-if="error || review.error" class="error" role="alert">{{ error || review.error }}</p>
      <p v-if="failedImages.length" class="error" role="alert">{{ failedImages.length }} 张封面加载失败，请关闭检查后重新读取或更换图片，再确认发布。</p>
      <p v-else-if="pendingImages" class="quiet" role="status">正在检查 {{ pendingImages }} 张封面…</p>
      <template v-if="selected">
        <div v-if="carousel" class="release-review-tools">
          <div class="segments" aria-label="访客类型">
            <button :class="{ on: !guest }" :aria-pressed="!guest" @click="choosePublic(false)">有邀请码</button>
            <button :class="{ on: guest }" :aria-pressed="guest" @click="choosePublic(true)">无邀请码</button>
          </div>
          <div class="segments" aria-label="图片尺寸">
            <button :class="{ on: !mobile }" :aria-pressed="!mobile" @click="mobile = false">桌面</button>
            <button :class="{ on: mobile }" :aria-pressed="mobile" @click="mobile = true">手机</button>
          </div>
        </div>
        <p v-if="selected.fallback" class="notice">这个版本没有公开轮播快照，无邀请码访客继续显示原始轮播。</p>
        <template v-else>
          <p v-if="selected.empty" class="notice">此访问方式在当前时段没有可展示内容。</p>
          <p v-if="changes" class="quiet">
            新增 {{ changes.added.length }} · 移出 {{ changes.removed.length }} · 顺序变化 {{ changes.reordered.length }}
            <template v-if="carousel"> · 横幅变化 {{ changes.bannerChanged.length }}</template>
          </p>
          <ol v-if="selected.entries.length" class="release-review-entries">
            <li v-for="entry in selected.entries" :key="placementRefKey(entry.ref)">
              <img v-if="image(entry)" :key="`${guest}:${mobile}:${image(entry)}`" :src="image(entry)" alt="" :class="{ wide: carousel }" @load="imageLoaded(entry, $event)" @error="imageFailed(entry)">
              <div>
                <strong>{{ entry.title }}</strong>
                <small>{{ failedImages.includes(placementRefKey(entry.ref)) ? '封面加载失败'
                  : image(entry) && !loadedImages.includes(image(entry)!) ? '正在检查封面'
                  : entry.visible ? '当前可展示' : '当前不展示' }}</small>
                <small v-if="carousel && entry.jump" class="release-jump">{{ entry.jump }}</small>
              </div>
              <button class="plain link" :aria-label="'试听 ' + entry.title" :disabled="!entry.audio" @click="listening = entry">试听</button>
            </li>
          </ol>
          <div v-if="listening" class="player"><strong>{{ listening.title }}</strong>
            <audio :key="listening.audio" :src="audioSource(listening)" controls autoplay preload="none" />
            <button class="plain" @click="listening = undefined">关闭试听</button>
          </div>
        </template>
      </template>
      <label v-if="requiresConfirmation" class="quiet">
        <input v-model="confirmEmpty" type="checkbox" :disabled="busy"> 确认至少一种访问方式当前无曲目展示
      </label>
    </div>
    <div class="actions release-review-footer">
      <button class="button" :disabled="busy" @click="emit('close')">取消</button>
      <button class="button primary" :disabled="busy || !!review.error || pendingImages > 0 || failedImages.length > 0 || (requiresConfirmation && !confirmEmpty)"
        @click="emit('confirm', confirmEmpty)">{{ review.targetVersion === null ? '确认发布' : '确认恢复' }}</button>
    </div>
  </dialog>
</template>

<style scoped>
.release-review { width: min(720px, 94vw); }
.release-review .panel-head p { margin: 4px 0 0; }
.release-review-body { padding: 16px; overflow: auto; }
.release-review-tools { display: flex; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.release-review-entries { padding-inline-start: 25px; }
.release-review-entries li { display: grid; grid-template-columns: auto minmax(0, 1fr) auto; align-items: center; gap: 10px; padding: 8px 0; border-bottom: 1px solid var(--line); }
.release-review-entries li:not(:has(img)) { grid-template-columns: minmax(0, 1fr) auto; }
.release-review-entries img { width: 48px; height: 48px; object-fit: cover; border-radius: 6px; }
.release-review-entries img.wide { width: 90px; }
.release-review-entries small { display: block; color: var(--quiet); }
.release-jump { overflow-wrap: anywhere; }
.release-review-footer { padding: 12px 16px; justify-content: flex-end; border-top: 1px solid var(--line); }
</style>
