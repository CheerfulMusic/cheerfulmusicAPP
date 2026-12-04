<script setup lang="ts">
import { computed, ref } from 'vue'
import { fixedAiContributions, releaseAiUses } from './ai-contributions'
import { locale } from '../../shared/i18n'
import { countryOptions } from '../identity/model/international-phone'
import { releaseCountryLabel, releaseGenreLabel, releaseGenreOptions } from './application-fields'
import { applicantGenders, copy as c, platformLabel, type Draft, type Order } from './api'
import { artistProfileLink, MAX_ARTIST_PROFILE_URL_LENGTH } from './artist-profiles'
import DistributionAgreement from './DistributionAgreement.vue'
import { embedsServiceAuthorization } from './service-agreement'
import DistributionCoverCrop from './DistributionCoverCrop.vue'
import type { CoverCrop } from './cover-crop'

const draft = defineModel<Draft>({ required: true })
const props = defineProps<{ order: Order; authorizationVersion: string; authorizationUrl?: string | null; busy: boolean; coverReviewMessage?: string; coverPending?: boolean; coverUploadMessage?: string; uploadProgress?: number }>()
const emit = defineEmits<{ save: []; review: []; upload: [kind: 'COVER' | 'EVIDENCE', file: File, crop?: CoverCrop]; refreshCover: [] }>()
const coverSource = ref<File>()
const operatorArtwork = computed(() => draft.value.coverRights === 'operator' || !props.order.cover)
function skipArtwork() {
  draft.value.coverRights = 'operator'
  draft.value.aiUses = releaseAiUses([])
}
function applyCover(file: File, crop: CoverCrop) {
  coverSource.value = undefined
  if (draft.value.coverRights === 'operator') draft.value.coverRights = ''
  emit('upload', 'COVER', file, crop)
}
const sections = computed(() => [c('歌曲信息', 'Song details'), c('申请人信息', 'Applicant'), c('版权与发行授权', 'Rights and authorization')])
const section = ref(0)
const error = ref('')
const genders = computed(applicantGenders)
const applicantGender = computed({
  get: () => Object.hasOwn(genders.value, draft.value.applicantGender) ? draft.value.applicantGender : '',
  set: value => { draft.value.applicantGender = value },
})
const genres = computed(releaseGenreOptions)
const countries = computed(() => countryOptions(locale.value))
const legacyGenre = computed(() => {
  const value = draft.value.genre
  return value && !genres.value.some(option => option.value === value) ? value : ''
})
const legacyCountry = computed(() => {
  const value = draft.value.country
  return value && !countries.value.some(option => option.country === value) ? value : ''
})
const form = ref<HTMLFormElement>()
const aiLabels = computed(() => ({
  writing: c('词曲', 'Writing'), voice: c('人声', 'Vocals'), production: c('制作', 'Production'),
}))
const artworkAi = computed({
  get: () => draft.value.aiUses.includes('artwork'),
  set: checked => { draft.value.aiUses = releaseAiUses(checked ? ['artwork'] : []) },
})
const profileError = computed(() => {
  if (!draft.value.hasArtistProfiles) return ''
  const filled = props.order.platforms.filter(({ id }) => draft.value.artistProfileUrls[id]?.trim())
  if (!filled.length) return c('请至少填写一个已选平台的艺人主页链接。', 'Enter an artist profile link for at least one selected platform.')
  const invalid = filled.find(({ id }) => !artistProfileLink(draft.value.artistProfileUrls[id]))
  return invalid
    ? platformLabel(invalid.id) + c('的链接无效。请粘贴以 https:// 或 http:// 开头的完整链接。', ' needs a full link starting with https:// or http://.')
    : ''
})
function setHasArtistProfiles(value: boolean) {
  draft.value.hasArtistProfiles = value
  if (!value) draft.value.artistProfileUrls = {}
  error.value = ''
}
function setArtistProfile(id: string, event: Event) {
  const value = (event.target as HTMLInputElement).value.trim()
  if (value) draft.value.artistProfileUrls[id] = value
  else delete draft.value.artistProfileUrls[id]
  error.value = ''
}
const needsEvidence = computed(() => ['licensed', 'cover'].includes(draft.value.rights) || (!operatorArtwork.value && draft.value.coverRights === 'licensed'))
const targetSection = computed(() => {
  const d = draft.value
  if (![d.title, d.artist, d.language, d.genre].every(value => value?.trim()) || profileError.value) return 0
  if (!applicantGender.value || ![d.applicant, d.email, d.country].every(value => value?.trim())
      || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(d.email)) return 1
  if (![d.rights, d.recordingOwner, d.compositionOwner].every(value => value?.trim())
      || (!operatorArtwork.value && !d.coverRights?.trim()) || d.authorizationVersion !== props.authorizationVersion || (needsEvidence.value && !props.order.evidence)) return 2
  return -1
})
function select(index: number) { section.value = index; error.value = '' }
function next() {
  if (!form.value?.reportValidity()) return
  if (section.value === 0 && profileError.value) { error.value = profileError.value; return }
  if (section.value < 2) { select(section.value + 1); return }
  if (targetSection.value >= 0) {
    section.value = targetSection.value
    error.value = section.value === 0 && profileError.value ? profileError.value
      : c('请补全此页所需资料。', 'Complete the required details on this tab.')
    return
  }
  if (operatorArtwork.value) skipArtwork()
  emit('review')
}
function choose(kind: 'COVER' | 'EVIDENCE', event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (file && kind === 'COVER') coverSource.value = file
  else if (file) emit('upload', kind, file)
  input.value = ''
}
</script>

<template>
  <form ref="form" class="distribution-panel" :inert="busy || undefined" :aria-busy="busy" @submit.prevent="next">
    <nav class="distribution-tabs" :aria-label="c('资料类别', 'Application sections')">
      <button v-for="(label, index) in sections" :key="index" type="button"
        :aria-current="section === index ? 'step' : undefined" :disabled="busy" @click="select(index)">{{ label }}</button>
    </nav>
    <div v-if="section === 0" class="distribution-fields">
      <label>{{ c('发行歌名', 'Release title') }}<input v-model.trim="draft.title" maxlength="100" required></label>
      <label>{{ c('个人艺人名称', 'Artist name') }}<input v-model.trim="draft.artist" maxlength="100" required></label>
      <label>{{ c('歌词语言', 'Lyrics language') }}
        <select v-model="draft.language" :aria-label="c('歌词语言', 'Lyrics language')" required>
          <option disabled value="">{{ c('选择语言', 'Select language') }}</option>
          <option value="zh">{{ c('中文', 'Chinese') }}</option><option value="en">{{ c('英文', 'English') }}</option>
          <option value="instrumental">{{ c('纯音乐', 'Instrumental') }}</option><option value="other">{{ c('其他 / 多语言', 'Other / multilingual') }}</option>
        </select>
      </label>
      <label>{{ c('曲风', 'Genre') }}
        <select v-model="draft.genre" :aria-label="c('曲风', 'Genre')" required>
          <option disabled value="">{{ c('选择曲风', 'Select genre') }}</option>
          <option v-if="legacyGenre" :value="legacyGenre">{{ releaseGenreLabel(legacyGenre) }}</option>
          <option v-for="genre in genres" :key="genre.value" :value="genre.value">{{ genre.label }}</option>
        </select>
      </label>
      <label>{{ c('作词署名', 'Lyricist') }}<input v-model.trim="draft.lyricist" maxlength="100" :placeholder="c('按实际贡献填写', 'Credit actual contributions')"></label>
      <label>{{ c('作曲署名', 'Composer') }}<input v-model.trim="draft.composer" maxlength="100" :placeholder="c('按实际贡献填写', 'Credit actual contributions')"></label>
      <fieldset class="distribution-wide distribution-artist-profiles" aria-describedby="distribution-profile-instructions">
        <legend>{{ c('是否已有平台艺人主页？', 'Do you already have artist profiles on music platforms?') }}</legend>
        <div class="distribution-profile-choices">
          <label v-for="value in [true, false]" :key="String(value)">
            <input name="distribution-artist-profiles" type="radio" :checked="draft.hasArtistProfiles === value"
              @change="setHasArtistProfiles(value)">
            {{ value ? c('是', 'Yes') : c('否', 'No') }}
          </label>
        </div>
        <div id="distribution-profile-instructions" class="distribution-profile-instructions">
          <strong>{{ c('在哪里找链接？', 'Where do I find the link?') }}</strong>
          <p>{{ c('在音乐平台打开你的艺人主页，点击「分享」并复制主页链接。填写已有主页可帮助运营核对艺人，避免同名作品归错。', 'Open your artist profile on the music platform, choose Share, and copy the profile link. This helps our team match the release to the correct artist.') }}</p>
        </div>
        <div v-if="draft.hasArtistProfiles" class="distribution-fields distribution-profile-fields">
          <p id="distribution-profile-minimum" class="distribution-wide">{{ c('至少填写一个已选发行平台的艺人主页。没有主页的平台可以留空。', 'Enter a profile link for at least one selected platform. Leave the others blank if you don’t have a profile there.') }}</p>
          <label v-for="platform in order.platforms" :key="platform.id">
            {{ platformLabel(platform.id) }} {{ c('艺人主页链接', 'artist profile link') }}
            <input :value="draft.artistProfileUrls[platform.id] ?? ''" type="url" inputmode="url" autocomplete="off"
              :maxlength="MAX_ARTIST_PROFILE_URL_LENGTH" placeholder="https://"
              aria-describedby="distribution-profile-minimum" @input="setArtistProfile(platform.id, $event)">
          </label>
        </div>
      </fieldset>
      <label class="distribution-wide">{{ c('发行封面（选填）', 'Release artwork (optional)') }}
        <small>{{ !operatorArtwork && order.cover ? order.cover.name : c('可上传 JPG 或 PNG，也可交由运营准备。', 'Upload JPG or PNG, or let our team prepare the artwork.') }}</small>
        <small>{{ c('最大 20 MB。确认方形取景后，服务器会转为 3000 × 3000。', 'Up to 20 MB. Confirm the square crop and we will convert it to 3000 × 3000.') }}</small>
        <input type="file" accept="image/png,image/jpeg" :disabled="busy" @change="choose('COVER', $event)">
      </label>
      <div v-if="coverUploadMessage" class="distribution-wide" role="status" aria-live="polite">
        <p>{{ coverUploadMessage }}</p>
        <progress :value="uploadProgress" max="100" :aria-label="c('封面上传进度', 'Artwork upload progress')" />
      </div>
      <div class="distribution-wide">
        <button v-if="draft.coverRights !== 'operator'" type="button" class="distribution-button" @click="skipArtwork">
          {{ c('跳过，由运营准备封面', 'Skip and let our team prepare artwork') }}
        </button>
        <p v-else role="status">{{ c('已选由运营准备封面。', 'Our team will prepare the artwork.') }}</p>
        <button v-if="draft.coverRights === 'operator' && order.cover" type="button" class="distribution-button" @click="draft.coverRights = ''">
          {{ c('改用当前封面', 'Use the current artwork') }}
        </button>
      </div>
      <div v-if="coverReviewMessage && draft.coverRights !== 'operator'" class="distribution-wide" role="status">
        <p>{{ coverReviewMessage }}</p>
        <button v-if="coverPending" class="distribution-button" type="button" :disabled="busy" @click="emit('refreshCover')">
          {{ c('刷新审核状态', 'Refresh review status') }}
        </button>
      </div>
    </div>
    <div v-else-if="section === 1" class="distribution-fields">
      <label class="distribution-wide">{{ c('申请人真实姓名', 'Applicant’s legal name') }}
        <input v-model.trim="draft.applicant" maxlength="100" autocomplete="name" required>
      </label>
      <label>{{ c('性别（必填）', 'Gender (required)') }}
        <select v-model="applicantGender" :aria-label="c('性别', 'Gender')" required>
          <option disabled value="">{{ c('请选择性别', 'Select gender') }}</option>
          <option v-for="(label, value) in genders" :key="value" :value="value">{{ label }}</option>
        </select>
      </label>
      <label>{{ c('联系邮箱', 'Contact email') }}<input v-model.trim="draft.email" type="email" maxlength="200" autocomplete="email" required></label>
      <label>{{ c('国家或地区', 'Country or region') }}
        <select v-model="draft.country" autocomplete="country" :aria-label="c('国家或地区', 'Country or region')" required>
          <option disabled value="">{{ c('请选择国家或地区', 'Select a country or region') }}</option>
          <option v-if="legacyCountry" :value="legacyCountry">{{ releaseCountryLabel(legacyCountry) }}</option>
          <option v-for="item in countries" :key="item.country" :value="item.country">{{ item.name }}</option>
        </select>
      </label>
    </div>
    <div v-else class="distribution-fields">
      <label>{{ c('权利来源', 'Rights source') }}
        <select v-model="draft.rights" :aria-label="c('权利来源', 'Rights source')" required><option disabled value="">{{ c('请选择', 'Select') }}</option>
          <option value="owned">{{ c('自有 / 满足发行授权', 'Owned or cleared for distribution') }}</option>
          <option value="licensed">{{ c('使用第三方授权素材', 'Licensed third-party material') }}</option>
          <option value="cover">{{ c('翻唱或改编', 'Cover or adaptation') }}</option>
        </select>
      </label>
      <label v-if="!operatorArtwork">{{ c('封面权利来源', 'Artwork rights') }}
        <select v-model="draft.coverRights" :aria-label="c('封面权利来源', 'Artwork rights')" required><option disabled value="">{{ c('请选择', 'Select') }}</option>
          <option value="owned">{{ c('自有或无需单独授权', 'Owned or separately cleared') }}</option>
          <option value="licensed">{{ c('第三方授权', 'Third-party license') }}</option>
        </select>
      </label>
      <label>{{ c('录音权利人', 'Recording rights holder') }}<input v-model.trim="draft.recordingOwner" maxlength="100" required></label>
      <label>{{ c('词曲权利人', 'Composition rights holder') }}<input v-model.trim="draft.compositionOwner" maxlength="100" required></label>
      <label class="distribution-wide">{{ c('授权证明', 'Proof of rights') }}
        <small>{{ order.evidence?.name ?? c('涉及第三方授权、翻唱或改编时上传', 'Required for third-party licenses, covers or adaptations') }}</small>
        <input type="file" accept="application/pdf,image/png,image/jpeg" :disabled="busy" @change="choose('EVIDENCE', $event)">
      </label>
      <fieldset class="distribution-wide distribution-checks">
        <legend>{{ c('AI 参与', 'AI contributions') }}</legend>
        <label v-for="id in fixedAiContributions" :key="id">
          <input type="checkbox" :value="id" checked disabled>{{ aiLabels[id] }}
        </label>
        <label v-if="!operatorArtwork"><input v-model="artworkAi" type="checkbox" value="artwork">{{ c('封面', 'Artwork') }}</label>
      </fieldset>
      <DistributionAgreement v-if="embedsServiceAuthorization(authorizationVersion)" class="distribution-wide" rights-only />
      <a v-else-if="authorizationUrl" class="distribution-link distribution-wide" :href="authorizationUrl" target="_blank" rel="noopener noreferrer">
        {{ c('查看发行授权声明', 'View authorization statement') }}
      </a>
      <details v-else class="distribution-wide">
        <summary>{{ c('查看发行授权声明（测试）', 'View authorization statement (preview)') }}</summary>
        <p>{{ c('此勾选用于验证所选平台的授权确认流程。预览申请仅用于测试，不会交付任何平台。', 'This confirms the authorization step for the selected platforms. Preview applications are used for testing only and are never delivered.') }}</p>
      </details>
      <label class="distribution-wide distribution-check">
        <input v-model="draft.authorizationVersion" type="checkbox" :true-value="authorizationVersion" false-value="" required>
        {{ c('我确认已具备所需发行权利，并同意发行授权声明', 'I confirm that I hold the required rights and accept the authorization statement') }}
      </label>
    </div>
    <p v-if="error" class="distribution-error" role="alert">{{ error }}</p>
    <div class="distribution-actions">
      <button type="button" class="distribution-button distribution-save" :disabled="busy" @click="$emit('save')">{{ c('保存草稿', 'Save draft') }}</button>
      <button v-if="section > 0" type="button" class="distribution-button" :disabled="busy" @click="select(section - 1)">{{ c('上一项', 'Previous') }}</button>
      <button class="distribution-button primary" type="submit" :disabled="busy">
        {{ section < 2 ? c('继续填写', 'Continue') : c('核对资料', 'Review details') }}
      </button>
    </div>
  </form>
  <DistributionCoverCrop v-if="coverSource" :file="coverSource" @close="coverSource = undefined" @apply="applyCover" />
</template>
