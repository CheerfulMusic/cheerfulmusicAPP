<script setup lang="ts">
import { getProfileTextReviews, type TextReview, type TextReviewKind } from '../../../shared/http/text-reviews'
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ApiError, currentCreatorId } from '../../../shared/http/api-client'
import { getImageReviews, type ImageReview, type ImageReviewKind, type ImageReviewStatus } from '../../../shared/http/image-reviews'
import ImageReviewNotice from '../../../shared/media/ImageReviewNotice.vue'
import TextReviewNotice from '../../../shared/media/TextReviewNotice.vue'
import { t } from '../../../shared/i18n'
import NavIcon from '../../../shared/ui/NavIcon.vue'
import SummitRewardCard from '../../music-events/SummitRewardCard.vue'
import {
  artistHomeUrl, getArtistProfile, ownerArtistCoverUrl, ownerAvatarUrl, ownerTrack, removeSongFromArtist, saveArtistProfile,
  setArtistVisibility, withdrawSongFromDiscover, type ArtistProfile, type ArtistRelease,
} from '../api/artist'
import type { CropPosition, ProfileImageKind } from '../model/profile-image'
import ArtistAvatar from '../components/ArtistAvatar.vue'
import ArtistHome from '../components/ArtistHome.vue'
import ProfileAccount from '../components/ProfileAccount.vue'
import ProfileImageCropDialog from '../components/ProfileImageCropDialog.vue'
import ProfileWorks from '../components/ProfileWorks.vue'
import AlbumManager from '../components/AlbumManager.vue'
import PublishSongDialog from '../components/PublishSongDialog.vue'

interface ImageDraft { file: File; url: string; source: File | string; position: CropPosition }

const profile = ref<ArtistProfile>()
const imageReviews = ref<Partial<Record<ImageReviewKind, ImageReviewStatus>>>({})
let active = true
const reviewRefresh = ref(0)
const avatarReview = ref<InstanceType<typeof ImageReviewNotice>>()
const coverReview = ref<InstanceType<typeof ImageReviewNotice>>()
const nameReview = ref<InstanceType<typeof TextReviewNotice>>()
const bioReview = ref<InstanceType<typeof TextReviewNotice>>()
const reviewListOpen = ref(false)
const reviewItems = computed(() => [
  { kind: 'PROFILE_AVATAR', notice: avatarReview.value },
  { kind: 'PROFILE_COVER', notice: coverReview.value },
  { kind: 'ARTIST_NAME', notice: nameReview.value },
  { kind: 'ARTIST_BIO', notice: bioReview.value },
].filter(item => item.notice?.presentation.visible))
const reviewTone = computed(() => reviewItems.value.some(item => item.notice?.presentation.tone === 'rejected') ? 'rejected' : 'neutral')
const reviewSummary = computed(() => reviewItems.value.length === 1 ? reviewItems.value[0]!.notice!.presentation.summary
  : t('有 {count} 项资料需要查看', { count: reviewItems.value.length }))
function fieldReview(kind: string) { return reviewItems.value.find(item => item.kind === kind)?.notice }
function openReviewSummary() {
  if (reviewItems.value.length === 1) reviewItems.value[0]!.notice?.open()
  else reviewListOpen.value = !reviewListOpen.value
}
async function editReviewedImage(kind: ProfileImageKind) {
  await setEditing(true)
  openImageEditor(kind)
}
async function editReviewedText(kind: 'ARTIST_NAME' | 'ARTIST_BIO') {
  await setEditing(true)
  if (kind === 'ARTIST_BIO') document.getElementById('profile-tagline')?.focus()
}
const route = useRoute()
const textReviews = ref<Partial<Record<TextReviewKind, TextReview>>>({})
async function refreshTextReviews() {
  const reviews = await getProfileTextReviews()
  if (reviews) textReviews.value = Object.fromEntries(reviews.map(review => [review.kind, review]))
}
const stageName = ref('')
const userId = ref('')
const tagline = ref('')
const avatar = ref<ImageDraft>()
const cover = ref<ImageDraft>()
const removeAvatar = ref(false)
const removeCover = ref(false)
const featuredReleaseId = ref<string | null>(null)
const editing = ref(false)
const preview = ref(false)
const loading = ref(true)
const saving = ref(false)
const imageEditor = ref<{ kind: ProfileImageKind; source?: File | string; position?: CropPosition }>()
const busy = computed(() => saving.value || Boolean(imageEditor.value))
const coverDragOver = ref(false)
const discoverRelease = ref<ArtistRelease>()
const discoverCover = computed(() => discoverRelease.value ? ownerTrack(discoverRelease.value).cover : '')
const notice = ref('')
const error = ref('')
const previewHeading = ref<HTMLElement>()
const editHeading = ref<HTMLElement>()
const linkInput = ref<HTMLInputElement>()
const showLink = ref(false)
const workCount = ref<number | null>(null)
const editButton = ref<HTMLButtonElement>()
const nameInput = ref<HTMLInputElement>()
const waveform = [7, 15, 34, 18, 9, 17, 29, 12, 22, 53, 16, 24, 10, 33, 17, 8]
const avatarSrc = computed(() => avatar.value?.url || (removeAvatar.value ? undefined
  : profile.value?.avatarKey ? ownerAvatarUrl(profile.value.avatarKey) : undefined))
const coverSrc = computed(() => cover.value?.url || (removeCover.value ? undefined
  : profile.value?.coverKey ? ownerArtistCoverUrl(profile.value.coverKey) : undefined))
const savedFeatured = computed(() => profile.value?.songs.find(song => song.id === profile.value?.featuredReleaseId))
const previewFeatured = computed(() => editing.value
  ? profile.value?.songs.find(song => song.id === featuredReleaseId.value)
  : savedFeatured.value)
const featuredChanged = computed(() => featuredReleaseId.value !== (savedFeatured.value?.id ?? null))
const dirty = computed(() => editing.value && Boolean(
  avatar.value || removeAvatar.value || cover.value || removeCover.value
  || stageName.value.trim() !== profile.value?.stageName || tagline.value.trim() !== profile.value?.tagline
  || featuredChanged.value,
))
const tracks = computed(() => profile.value?.songs.map(ownerTrack) || [])
const homeRoute = computed(() => ({ name: 'artist-home', params: { id: profile.value?.publicId || '' } }))
const link = computed(() => profile.value?.publicId ? artistHomeUrl(profile.value.publicId) : '')
const returnToSong = computed(() => {
  const id = route.query.publishWork
  return typeof id === 'string' && /^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}$/i.test(id)
    ? { name: 'work-detail', params: { id }, query: { show: 'publication' } } : null
})

function revokeImage(draft?: ImageDraft) {
  if (draft) URL.revokeObjectURL(draft.url)
}
function clearImageDrafts() {
  imageEditor.value = undefined
  coverDragOver.value = false
  revokeImage(avatar.value)
  revokeImage(cover.value)
  avatar.value = undefined
  cover.value = undefined
}
function updateProfile(value: ArtistProfile) {
  const keepFeaturedDraft = editing.value && featuredChanged.value && (
    featuredReleaseId.value === null || value.songs.some(song => song.id === featuredReleaseId.value)
  )
  profile.value = value
  if (!keepFeaturedDraft) featuredReleaseId.value = savedFeatured.value?.id ?? null
}
function updateDiscoverRelease(song: ArtistRelease) {
  const current = profile.value
  if (!current) return
  updateProfile({ ...current, songs: current.songs.map(item => item.id === song.id ? song : item) })
}
function apply(value: ArtistProfile) {
  profile.value = value
  userId.value = currentCreatorId()
  stageName.value = value.stageName
  tagline.value = value.tagline
  removeAvatar.value = false
  removeCover.value = false
  featuredReleaseId.value = savedFeatured.value?.id ?? null
  clearImageDrafts()
}
function openImageEditor(kind: ProfileImageKind, file?: File) {
  if (!editing.value || busy.value) return
  error.value = ''
  const draft = kind === 'avatar' ? avatar.value : cover.value
  const saved = kind === 'avatar' ? avatarSrc.value : coverSrc.value
  imageEditor.value = file ? { kind, source: file } : { kind, source: draft?.source ?? saved, position: draft?.position }
}
function applyImageCrop(file: File, source: File | string, position: CropPosition) {
  const kind = imageEditor.value?.kind
  if (!kind) return
  const draft = kind === 'avatar' ? avatar : cover
  const remove = kind === 'avatar' ? removeAvatar : removeCover
  revokeImage(draft.value)
  draft.value = { file, source, position, url: URL.createObjectURL(file) }
  remove.value = false
  imageEditor.value = undefined
}
function dragCover(event: DragEvent) {
  if (busy.value || !event.dataTransfer?.types.includes('Files')) return
  event.preventDefault()
  event.dataTransfer.dropEffect = 'copy'
  coverDragOver.value = true
}
function leaveCoverDrop(event: DragEvent) {
  if (!(event.currentTarget as HTMLElement).contains(event.relatedTarget as Node | null)) coverDragOver.value = false
}
function dropCover(event: DragEvent) {
  coverDragOver.value = false
  const file = event.dataTransfer?.files[0]
  if (file) openImageEditor('cover', file)
}
function useDefaultAvatar() {
  revokeImage(avatar.value)
  avatar.value = undefined
  removeAvatar.value = Boolean(profile.value?.avatarKey)
}
function useDefaultCover() {
  revokeImage(cover.value)
  cover.value = undefined
  removeCover.value = Boolean(profile.value?.coverKey)
}
async function setEditing(value: boolean) {
  editing.value = value
  await nextTick()
  const target = value ? nameInput.value : editButton.value
  target?.focus()
}
function editProfile() {
  if (!profile.value || busy.value) return
  apply(profile.value)
  notice.value = ''
  error.value = ''
  void setEditing(true)
}
function cancelEdits() {
  if (profile.value) apply(profile.value)
  error.value = ''
  void setEditing(false)
}
function report(cause: unknown, fallback: string) {
  error.value = cause instanceof Error ? cause.message : fallback
}
async function load() {
  loading.value = true
  error.value = ''
  try {
    apply(await getArtistProfile())
    await Promise.all([refreshImageReviews(), refreshTextReviews()])
  }
  catch (cause) { report(cause, '暂时无法读取资料，请重试。') }
  finally { loading.value = false }
}
async function refreshImageReviews() {
  const reviews = await getImageReviews()
  if (reviews) imageReviews.value = Object.fromEntries(reviews.map(({ kind, status }) => [kind, status]))
}
async function reviewChanged(review: ImageReview | TextReview) {
  if (review.status !== 'APPROVED' || !profile.value || saving.value) return
  const owner = currentCreatorId()
  try {
    const value = await getArtistProfile()
    if (!active || owner !== currentCreatorId()) return
    // A background decision must not discard unsaved text, crops or featured-song choices.
    if (editing.value) updateProfile(value)
    else apply(value)
  } catch { if (active && owner === currentCreatorId()) error.value = '审核结果已更新，资料暂时读取失败，请刷新核对。' }
}
async function save() {
  if (busy.value || !dirty.value) return
  notice.value = ''
  error.value = ''
  saving.value = true
  try {
    apply(await saveArtistProfile(stageName.value.trim(), tagline.value.trim(), avatar.value?.file, removeAvatar.value, {
      cover: cover.value?.file,
      removeCover: removeCover.value,
      featuredReleaseId: featuredChanged.value ? featuredReleaseId.value : undefined,
    }))
    await Promise.all([refreshImageReviews(), refreshTextReviews()])
    reviewRefresh.value++
    notice.value = Object.values(textReviews.value).some(review => review.status !== 'APPROVED')
      || Object.values(imageReviews.value).some(status => status !== 'APPROVED')
      ? '资料已处理，请查看各项审核状态。' : '资料已保存。'
  } catch (cause) {
    report(cause, '资料保存失败，请重试。')
    if (cause instanceof ApiError && cause.code === 'INVALID_ARTIST_FEATURED_RELEASE') {
      try { updateProfile(await getArtistProfile()) } catch { /* 保留草稿，仍可手动选择最新发布后重试。 */ }
    }
    return
  }
  finally { saving.value = false }
  await setEditing(false)
}
async function changeVisibility(published: boolean) {
  if (busy.value || (published && (dirty.value || !profile.value?.stageName))) return
  if (!published && !window.confirm(t('隐藏主页后，访客将无法访问主页和其中的歌曲，已发布到「广场」的歌曲也会撤回。确定隐藏吗？'))) return
  notice.value = ''
  error.value = ''
  saving.value = true
  try {
    updateProfile(await setArtistVisibility(published))
    notice.value = published ? '歌手主页已发布。' : '歌手主页已隐藏。'
    showLink.value = false
    if (published) await showPreview(false)
  } catch (cause) { report(cause, '主页状态更新失败，请重试。') }
  finally { saving.value = false }
}
async function remove(song: ArtistRelease) {
  const prompt = song.onDiscover
    ? '《{title}》将从歌手主页和「广场」移除，原作品仍保存在「我的音乐」。确定移出吗？'
    : '从主页移出《{title}》？'
  if (busy.value || !window.confirm(t(prompt, { title: song.title }))) return
  notice.value = ''
  error.value = ''
  saving.value = true
  try {
    updateProfile(await removeSongFromArtist(song.workId))
    notice.value = '歌曲已移出主页。'
  } catch (cause) { report(cause, '暂时无法移出歌曲，请重试。') }
  finally { saving.value = false }
}
async function withdraw(song: ArtistRelease) {
  if (busy.value || !window.confirm(t('从「广场」撤回《{title}》？访客仍可在你的歌手主页试听。', { title: song.title }))) return
  notice.value = ''
  error.value = ''
  saving.value = true
  try {
    updateProfile(await withdrawSongFromDiscover(song.workId))
    notice.value = '歌曲已从广场撤回。'
  } catch (cause) { report(cause, '暂时无法撤回歌曲，请重试。') }
  finally { saving.value = false }
}
async function copyLink() {
  showLink.value = true
  try {
    await navigator.clipboard.writeText(link.value)
    notice.value = '主页链接已复制。'
  } catch {
    await nextTick()
    linkInput.value?.focus()
  }
}
async function showPreview(value: boolean) {
  preview.value = value
  await nextTick()
  if (value) previewHeading.value?.focus()
  else editHeading.value?.focus()
}
onMounted(load)
onBeforeUnmount(() => { active = false; clearImageDrafts() })
</script>

<template>
  <div class="my-artist" :class="{ 'showing-home-preview': preview }">
    <p v-if="notice" class="notice" role="status">{{ t(notice) }}</p>
    <p v-if="error" class="notice error" role="alert">{{ t(error) }}</p>
    <template v-if="profile">
      <ImageReviewNotice ref="avatarReview" kind="PROFILE_AVATAR" :refresh-key="reviewRefresh" headless editable @changed="reviewChanged" @edit="editReviewedImage('avatar')" />
      <ImageReviewNotice ref="coverReview" kind="PROFILE_COVER" :refresh-key="reviewRefresh" headless editable @changed="reviewChanged" @edit="editReviewedImage('cover')" />
      <TextReviewNotice ref="nameReview" kind="ARTIST_NAME" :initial-review="textReviews.ARTIST_NAME" :refresh-key="reviewRefresh" headless editable @changed="reviewChanged" @edit="editReviewedText('ARTIST_NAME')" />
      <TextReviewNotice ref="bioReview" kind="ARTIST_BIO" :initial-review="textReviews.ARTIST_BIO" :refresh-key="reviewRefresh" headless editable @changed="reviewChanged" @edit="editReviewedText('ARTIST_BIO')" />
    </template>
    <p v-if="loading" class="notice" role="status">{{ t('正在读取资料…') }}</p>
    <button v-else-if="!profile" type="button" class="button secondary" @click="load">{{ t('重试') }}</button>
    <template v-else-if="preview">
      <div ref="previewHeading" class="artist-preview-bar" tabindex="-1">
        <button type="button" class="text-button" @click="showPreview(false)">{{ t('返回我的资料') }}</button>
        <span>{{ t('访客视角预览') }}</span>
      </div>
      <ArtistHome
        :name="editing ? stageName : profile.stageName"
        :tagline="editing ? tagline : profile.tagline"
        :avatar="avatarSrc"
        :cover="coverSrc"
        :tracks="tracks"
        :featured-track-id="previewFeatured?.assetId"
      />
      <div v-if="!profile.published" class="artist-preview-publish">
        <p v-if="dirty || !profile.stageName">{{ t('请先保存艺名和资料，再发布主页。') }}</p>
        <p v-else>{{ t('发布后，访客可以查看这些资料和试听上方的歌曲。') }}</p>
        <button class="button" type="button" :disabled="busy || dirty || !profile.stageName" @click="changeVisibility(true)">{{ t('发布歌手主页') }}</button>
      </div>
    </template>
    <template v-else>
      <RouterLink v-if="returnToSong" :to="returnToSong" class="button secondary profile-return-song">
        {{ t(profile.published ? '返回歌曲继续公开' : '返回歌曲') }}
      </RouterLink>
      <header class="profile-heading">
        <h1 ref="editHeading" tabindex="-1">{{ t('我的资料') }}</h1>
        <p>{{ t('管理个人信息、作品与账号设置') }}</p>
      </header>
      <div class="profile-card profile-overview">
      <section class="profile-summary" aria-labelledby="profile-summary-name">
        <div class="profile-avatar-wrap">
          <ArtistAvatar v-if="avatarSrc" :name="stageName" :src="avatarSrc" />
          <span v-else class="profile-avatar-default" aria-hidden="true"><img src="/brand/logo-symbol.svg" alt=""></span>
          <button v-if="editing" class="profile-avatar-camera" type="button" :aria-label="t('编辑头像')" :title="t('编辑头像')" :disabled="saving" @click="openImageEditor('avatar')">
            <span aria-hidden="true"></span>
          </button>
        </div>
        <div class="profile-summary-copy">
          <h2 id="profile-summary-name">{{ profile.stageName || t('你的艺名') }}</h2>
          <p v-if="profile.tagline">{{ profile.tagline }}</p>
          <button v-if="fieldReview('PROFILE_AVATAR')" type="button" class="profile-review-badge" :class="fieldReview('PROFILE_AVATAR')!.presentation.tone" @click="avatarReview?.open()">{{ t('头像') }} · {{ avatarReview!.presentation.badge }}</button>
          <dl class="profile-stats">
            <div v-if="workCount !== null"><dt>{{ t('作品') }}</dt><dd>{{ workCount }}</dd></div>
            <div><dt>{{ t('主页作品') }}</dt><dd>{{ profile.songs.length }}</dd></div>
          </dl>
        </div>
        <div class="profile-summary-actions">
          <div class="profile-wave" aria-hidden="true"><span v-for="(height, index) in waveform" :key="index" :style="{ height: height + 'px' }"></span></div>
          <button v-if="!editing" ref="editButton" type="button" class="profile-pill profile-edit-button" :disabled="busy" @click="editProfile">{{ t('编辑资料') }}</button>
        </div>
      </section>
      <div v-if="reviewItems.length" class="profile-review-summary" :class="reviewTone">
        <button type="button" class="profile-review-toggle" :aria-expanded="reviewItems.length > 1 ? reviewListOpen : undefined" @click="openReviewSummary">
          <span aria-hidden="true">ⓘ</span><span role="status" aria-live="polite">{{ reviewSummary }}</span>
          <span class="profile-review-action">{{ t(reviewItems.length === 1 && reviewTone === 'rejected' ? '查看原因' : '查看状态') }} <span aria-hidden="true">›</span></span>
        </button>
        <ul v-if="reviewListOpen && reviewItems.length > 1" class="profile-review-list">
          <li v-for="item in reviewItems" :key="item.kind"><button type="button" @click="item.notice?.open()">{{ item.notice!.presentation.summary }} <span aria-hidden="true">›</span></button></li>
        </ul>
      </div>
      </div>
      <SummitRewardCard :celebrate="false" :artist-id="profile.published ? profile.publicId : null" />
      <div class="profile-columns">
        <form class="profile-card profile-form" aria-labelledby="profile-basic-title" @submit.prevent="save">
          <h2 id="profile-basic-title" class="profile-card-title"><NavIcon name="account" />{{ t('基本信息') }}</h2>
          <fieldset :disabled="saving">
            <template v-if="editing">
              <div class="profile-form-row">
                <label for="profile-stage-name">{{ t('艺名') }}</label>
                <div><input id="profile-stage-name" ref="nameInput" v-model="stageName" maxlength="30" :required="profile.published" :placeholder="t('填写你想在主页显示的名字')">
                  <button v-if="fieldReview('ARTIST_NAME')" type="button" class="profile-review-badge" :class="nameReview!.presentation.tone" @click="nameReview?.open()">{{ nameReview!.presentation.badge }}</button>
                </div>
              </div>
              <div class="profile-form-row profile-user-id">
                <span>{{ t('用户编号') }}</span>
                <span class="profile-user-id-value">{{ userId || '—' }}</span>
              </div>
              <div class="profile-form-row profile-tagline">
                <label for="profile-tagline">{{ t('个人简介') }}</label>
                <div><span class="profile-signature-input">
                  <textarea id="profile-tagline" v-model="tagline" rows="2" maxlength="120" :placeholder="t('写一句话介绍自己（选填）')" />
                  <small aria-hidden="true">{{ tagline.length }} / 120</small>
                </span><button v-if="fieldReview('ARTIST_BIO')" type="button" class="profile-review-badge" :class="bioReview!.presentation.tone" @click="bioReview?.open()">{{ bioReview!.presentation.badge }}</button></div>
              </div>
              <div class="profile-form-row">
                <span>{{ t('主页封面') }}</span>
                <div class="profile-cover-settings">
                  <button type="button" class="profile-cover-drop" :class="{ 'is-drop-target': coverDragOver }" :disabled="saving"
                    @click="openImageEditor('cover')" @dragenter="dragCover" @dragover="dragCover" @dragleave="leaveCoverDrop" @drop.prevent="dropCover">
                    <img v-if="coverSrc" class="profile-cover-thumbnail" :src="coverSrc" alt="">
                    <span>
                      <strong>{{ t(coverSrc ? '编辑主页封面' : '上传主页封面') }}</strong>
                      <small>{{ t('也可将图片拖到这里') }}</small>
                    </span>
                  </button>
                  <div class="profile-inline-actions">
                    <button v-if="fieldReview('PROFILE_COVER')" type="button" class="profile-review-badge" :class="coverReview!.presentation.tone" @click="coverReview?.open()">{{ coverReview!.presentation.badge }}</button>
                    <button v-if="coverSrc" type="button" class="profile-pill" @click="useDefaultCover">{{ t('恢复默认封面') }}</button>
                    <small class="profile-field-hint">{{ t('JPG、PNG 或 WebP，原图最大 50 MB') }}</small>
                  </div>
                </div>
              </div>
              <label v-if="profile.songs.length" class="profile-form-row">
                <span>{{ t('代表作') }}</span>
                <select v-model="featuredReleaseId">
                  <option :value="null">{{ t('自动使用最新发布') }}</option>
                  <option v-for="song in profile.songs" :key="song.id" :value="song.id">{{ song.title }}</option>
                </select>
              </label>
              <div v-else class="profile-form-row">
                <span>{{ t('代表作') }}</span>
                <span class="profile-field-hint">{{ t('发布作品后可选择代表作。') }}</span>
              </div>
            </template>
            <dl v-else class="profile-values">
              <div class="profile-form-row">
                <dt>{{ t('艺名') }}</dt>
                <dd :class="{ empty: !profile.stageName }">{{ profile.stageName || '—' }}
                  <button v-if="fieldReview('ARTIST_NAME')" type="button" class="profile-review-badge" :class="nameReview!.presentation.tone" @click="nameReview?.open()">{{ nameReview!.presentation.badge }}</button>
                </dd>
              </div>
              <div class="profile-form-row profile-user-id">
                <dt>{{ t('用户编号') }}</dt>
                <dd class="profile-user-id-value">{{ userId || '—' }}</dd>
              </div>
              <div class="profile-form-row">
                <dt>{{ t('个人简介') }}</dt>
                <dd :class="{ empty: !profile.tagline }">{{ profile.tagline || '—' }}
                  <button v-if="fieldReview('ARTIST_BIO')" type="button" class="profile-review-badge" :class="bioReview!.presentation.tone" @click="bioReview?.open()">{{ bioReview!.presentation.badge }}</button>
                </dd>
              </div>
              <div class="profile-form-row">
                <dt>{{ t('主页封面') }}</dt>
                <dd>
                  <img v-if="coverSrc" class="profile-cover-thumbnail" :src="coverSrc" :alt="t('自定义封面')">
                  <span v-else class="empty">{{ t('默认封面') }}</span>
                  <button v-if="fieldReview('PROFILE_COVER')" type="button" class="profile-review-badge" :class="coverReview!.presentation.tone" @click="coverReview?.open()">{{ coverReview!.presentation.badge }}</button>
                </dd>
              </div>
              <div class="profile-form-row">
                <dt>{{ t('代表作') }}</dt>
                <dd :class="{ empty: !savedFeatured }">{{ savedFeatured?.title || t(profile.songs.length ? '自动使用最新发布' : '发布作品后可选择代表作。') }}</dd>
              </div>
            </dl>
            <div class="profile-form-row">
              <span>{{ t('歌手主页') }}</span>
              <div class="profile-inline-actions">
                <span class="profile-visibility" :class="{ published: profile.published }">{{ t(profile.published ? '已公开' : '未公开') }}</span>
                <button v-if="!profile.published && returnToSong && profile.stageName && !dirty" type="button"
                  class="profile-pill profile-save" @click="changeVisibility(true)">{{ t('发布歌手主页') }}</button>
                <button type="button" class="profile-pill" @click="showPreview(true)">{{ t(profile.published ? '预览歌手主页' : '预览并公开主页') }}</button>
                <template v-if="profile.published">
                  <RouterLink class="profile-pill" :to="homeRoute">{{ t('查看主页') }}</RouterLink>
                  <button type="button" class="profile-pill" @click="copyLink">{{ t('复制主页链接') }}</button>
                  <button type="button" class="profile-pill" @click="changeVisibility(false)">{{ t('隐藏主页') }}</button>
                </template>
              </div>
            </div>
            <label v-if="showLink" class="profile-form-row">
              <span>{{ t('主页链接') }}</span>
              <input ref="linkInput" readonly :value="link" @focus="linkInput?.select()">
            </label>
            <div v-if="editing" class="profile-form-row profile-form-footer">
              <div class="profile-inline-actions">
                <button type="submit" class="profile-pill profile-save" :disabled="busy || !dirty">
                  {{ t(saving ? '正在保存…' : '保存修改') }}
                </button>
                <button type="button" class="profile-pill" @click="cancelEdits">{{ t('取消') }}</button>
                <button v-if="avatarSrc" type="button" class="profile-avatar-reset" @click="useDefaultAvatar">{{ t('使用默认头像') }}</button>
              </div>
            </div>
          </fieldset>
        </form>
        <ProfileAccount />
      </div>
      <ProfileWorks :songs="profile.songs" :published="profile.published" :busy="busy"
        @publish="discoverRelease = $event" @remove="remove" @withdraw="withdraw" @library-count="workCount = $event" />
      <AlbumManager :profile="profile" />
      <PublishSongDialog v-if="discoverRelease" :source="discoverRelease" :cover="discoverCover" discover
        @published-to-discover="updateDiscoverRelease" @close="discoverRelease = undefined" />
      <ProfileImageCropDialog v-if="imageEditor" :kind="imageEditor.kind" :source="imageEditor.source" :initial-position="imageEditor.position"
        @apply="applyImageCrop" @close="imageEditor = undefined" />
    </template>
  </div>
</template>

<style scoped>
.profile-return-song { margin-bottom: 12px; }
.my-artist {
  --profile-card: #fffafb;
  --profile-line: #eddee2;
  --profile-shadow: 0 2px 7px #70354908;
  max-width: 1080px;
  margin-inline: auto;
  padding-bottom: 6px;
}
.my-artist.showing-home-preview { max-width: 1348px; }
.profile-heading { display: flex; align-items: baseline; flex-wrap: wrap; gap: 4px 16px; margin-bottom: 16px; }
.profile-heading h1 { margin: 0; font-size: clamp(28px, 4vw, 34px); font-weight: 800; line-height: 1.18; }
.profile-heading p { margin: 0; color: var(--muted); font-size: 13px; }
.profile-card { min-width: 0; border: 1px solid var(--profile-line); border-radius: 16px; background: var(--profile-card); box-shadow: var(--profile-shadow); }
.profile-summary { display: flex; align-items: center; gap: clamp(18px, 3vw, 34px); padding: 17px 19px 17px clamp(18px, 4vw, 42px); }
.profile-overview { overflow: hidden; }
.profile-review-summary { border-top: 1px solid var(--profile-line); color: #75646a; font-size: 13px; }
.profile-review-summary.rejected { color: #a93624; }
.profile-review-toggle { display: flex; align-items: center; gap: 10px; width: 100%; min-height: 44px; padding: 8px clamp(16px, 3vw, 30px); border: 0; background: none; color: inherit; font: inherit; text-align: left; cursor: pointer; }
.profile-review-action { margin-left: auto; white-space: nowrap; font-size: 12px; }
.profile-review-action > span { margin-left: 4px; }
.profile-review-list { margin: 0; padding: 0 16px 10px 34px; list-style: none; }
.profile-review-list button { min-height: 40px; padding: 6px 0; border: 0; background: none; font: inherit; color: inherit; text-align: left; cursor: pointer; }
.profile-review-list button span { margin-left: 8px; }
.profile-review-badge { display: inline-flex; align-items: center; vertical-align: middle; min-height: 28px; margin: 4px 0 4px 7px; padding: 3px 8px; border: 1px solid #e9dfe2; border-radius: 7px; background: #fff8f6; color: #79632f; font: inherit; font-size: 11px; line-height: 1.4; cursor: pointer; white-space: normal; }
.profile-review-badge.rejected { border-color: #f0d4cb; color: #a93624; }
.profile-review-badge.neutral { background: #f7f4f5; color: #75646a; }
.profile-review-toggle:focus-visible, .profile-review-list button:focus-visible, .profile-review-badge:focus-visible { outline: 2px solid var(--accent-text); outline-offset: -3px; }
.profile-avatar-wrap { --artist-avatar-size: clamp(70px, 9vw, 98px); flex: none; position: relative; display: grid; }
.profile-avatar-default {
  display: grid;
  width: var(--artist-avatar-size);
  aspect-ratio: 1;
  place-items: center;
  border-radius: 50%;
  background: radial-gradient(circle at 22% 18%, #ffe1c3, transparent 58%), linear-gradient(135deg, #ffb795, #eb91bb);
}
.profile-avatar-default img { width: 48%; height: auto; }
.profile-avatar-camera {
  position: absolute; display: grid; place-items: center; right: 0; bottom: 0; width: 26px; height: 26px;
  padding: 0; border: 2px solid var(--profile-card); border-radius: 50%; background: #332c30; color: #fff; cursor: pointer;
}
.profile-avatar-camera span { position: relative; width: 11px; height: 8px; border: 1px solid; border-radius: 2px; }
.profile-avatar-camera span::before, .profile-avatar-camera span::after { position: absolute; content: ''; }
.profile-avatar-camera span::before { width: 3px; height: 3px; border: 1px solid; border-radius: 50%; inset: 1.5px auto auto 3px; }
.profile-avatar-camera span::after { width: 4px; height: 2px; border-radius: 1px; top: -2px; left: 2px; background: currentColor; }
.profile-summary-copy { flex: 1; min-width: 0; }
.profile-summary h2 { margin: 0; font-size: clamp(17px, 3vw, 21px); line-height: 1.35; overflow-wrap: anywhere; }
.profile-summary-copy > p { margin: 4px 0 0; color: var(--muted); font-size: 13px; white-space: pre-line; overflow-wrap: anywhere; }
.profile-stats { display: flex; align-items: center; flex-wrap: wrap; gap: 7px 0; margin: 13px 0 0; }
.profile-stats div { display: inline-flex; flex-direction: row-reverse; align-items: baseline; gap: 5px; }
.profile-stats div + div { margin-left: 14px; padding-left: 14px; border-left: 1px solid var(--profile-line); }
.profile-stats dt { color: var(--muted); font-size: 12px; }
.profile-stats dd { margin: 0; font-size: 16px; font-weight: 750; line-height: 1.15; font-variant-numeric: tabular-nums; }
.profile-summary-actions { display: flex; align-items: center; gap: clamp(12px, 2vw, 26px); }
.profile-wave { display: flex; align-items: center; gap: 5px; color: #ff9079; }
.profile-wave span { width: 5px; max-height: 42px; border-radius: 8px; background: linear-gradient(currentColor, #ffc9bd); opacity: .28; }
.profile-wave span:nth-child(even) { opacity: .18; }
.profile-columns { display: grid; grid-template-columns: minmax(0, 1.85fr) minmax(0, 1fr); gap: 13px 16px; margin: 13px 0; }
.profile-form { padding: 14px clamp(14px, 2.15vw, 32px) 15px; }
.profile-card-title { display: flex; align-items: center; gap: 7px; margin: 0 0 13px; font-size: 15px; line-height: 1.4; }
.profile-card-title svg { flex: none; width: 17px; height: 17px; color: var(--accent-text); }
.profile-form fieldset { padding: 0; margin: 0; min-width: 0; border: 0; }
.profile-form-row { display: grid; grid-template-columns: 80px minmax(0, 1fr); align-items: center; gap: 8px 12px; margin: 0 0 13px; font-size: 13px; }
.profile-form-row > span:first-child, .profile-values dt { font-weight: 560; }
.profile-values, .profile-values dd { margin: 0; }
.profile-values .profile-form-row { align-items: start; padding-block: 5px; }
.profile-values dd { white-space: pre-wrap; overflow-wrap: anywhere; }
.profile-values .empty { color: var(--muted); }
.profile-user-id-value { min-width: 0; overflow-wrap: anywhere; user-select: text; font-variant-numeric: tabular-nums; }
.profile-form-row input, .profile-form-row textarea, .profile-form-row select {
  width: 100%; min-width: 0; padding: 7px 11px; border: 1px solid #e9dbdf; border-radius: 9px;
  background: #fffafb; color: var(--ink); font: inherit; line-height: 1.45;
}
.profile-form-row input, .profile-form-row select { min-height: 34px; }
.profile-cover-settings { display: grid; gap: 7px; min-width: 0; }
.profile-cover-drop {
  display: flex; flex-wrap: wrap; align-items: center; gap: 8px 11px; min-height: 56px; min-width: 0; padding: 8px 10px;
  border: 1px dashed #dabfc7; border-radius: 9px; background: #fff8f6; color: var(--ink); font: inherit; text-align: left; cursor: pointer;
}
.profile-cover-drop :is(strong, small) { display: block; }
.profile-cover-drop strong { font-weight: 650; }
.profile-cover-drop small { margin-top: 2px; color: var(--muted); font-size: 11px; }
.profile-cover-drop:hover, .profile-cover-drop.is-drop-target { border-color: var(--accent-text); background: #ffeae4; }
.profile-cover-drop:focus-visible { outline: 2px solid var(--accent-text); outline-offset: 3px; }
.profile-cover-drop .profile-cover-thumbnail { width: min(100%, 136px); }
.profile-cover-thumbnail {
  display: block; width: min(100%, 180px); aspect-ratio: 4 / 1; object-fit: cover;
  border: 1px solid var(--profile-line); border-radius: 8px;
}
.profile-field-hint { color: var(--muted); }
.profile-inline-actions .profile-field-hint { font-size: 11px; }
.profile-tagline { align-items: start; }
.profile-tagline > span:first-child { padding-top: 8px; }
.profile-signature-input { position: relative; display: flex; min-width: 0; }
.profile-form-row textarea { min-height: 62px; padding-bottom: 18px; resize: vertical; }
.profile-signature-input small { position: absolute; right: 9px; bottom: 4px; color: var(--muted); font-size: 10px; pointer-events: none; }
.profile-inline-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 5px 7px; }
.profile-visibility { display: inline-flex; padding: 3px 9px; border-radius: 24px; background: #f8edf0; color: #765e68; font-size: 11px; }
.profile-visibility.published { background: #e6f3ec; color: #2b6448; }
.profile-pill {
  display: inline-flex; align-items: center; justify-content: center; padding: 5px 11px; min-height: 29px;
  border: 1px solid var(--profile-line); border-radius: 24px; background: #fff8f6; color: var(--ink);
  font: inherit; font-size: 12px; line-height: 1.35; text-decoration: none; cursor: pointer;
}
.profile-pill:hover:not(:disabled) { background: #ffeae4; color: var(--accent-text); }
.profile-pill:disabled { opacity: .55; cursor: default; }
.profile-edit-button { min-height: 34px; padding-inline: 14px; border-color: transparent; background: #ffe7df; white-space: nowrap; font-weight: 650; }
.profile-form-footer { margin-bottom: 0; }
.profile-form-footer > div { grid-column: 2; }
.profile-save { padding-inline: 15px; border-color: #ed4a2d; background: linear-gradient(180deg, #ff643f, #ef4528); color: #fff; font-weight: 700; }
.profile-save:hover:not(:disabled) { background: #dd3b23; color: #fff; }
.profile-avatar-reset { padding: 4px; border: 0; background: none; color: var(--muted); font-size: 12px; cursor: pointer; }
.profile-avatar-reset:hover { color: var(--accent-text); text-decoration: underline; }
.artist-preview-bar { margin: 0 0 14px; }
.artist-preview-publish { margin-top: 22px; }
.artist-preview-bar { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.artist-preview-bar span, .artist-preview-publish p { color: var(--muted); }
@media (max-width: 890px) { .profile-wave { display: none; } }
@media (max-width: 680px) {
  .profile-columns { grid-template-columns: minmax(0, 1fr); }
  .profile-summary { gap: 13px; flex-wrap: wrap; }
  .profile-summary-actions { margin-left: auto; }
  .profile-form-row { grid-template-columns: 67px minmax(0, 1fr); gap: 6px 8px; }
  .profile-pill, .profile-avatar-camera { min-height: 34px; }
  .profile-avatar-camera { width: 34px; }
}
</style>
