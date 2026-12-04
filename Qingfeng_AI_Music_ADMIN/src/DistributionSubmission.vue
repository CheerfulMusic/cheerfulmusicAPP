<script setup lang="ts">
import { computed } from 'vue'
import { channelName, type Distribution } from './model'

const props = defineProps<{
  draft: NonNullable<Distribution['draft']>
  cover?: string | null
  evidence?: string | null
  reviewNote?: string | null
}>()

const languages = { zh: '中文', en: '英文', instrumental: '纯音乐', other: '其他 / 多语言' }
const genres = { pop: '流行', rock: '摇滚', electronic: '电子', 'hip-hop': '嘻哈', other: '其他' }
const rights = { owned: '自有 / 满足发行授权', licensed: '使用第三方授权素材', cover: '翻唱或改编' }
const coverRights = { owned: '自有或无需单独授权', licensed: '第三方授权', operator: '由运营准备封面' }
const aiUses = { writing: '词曲', voice: '人声', production: '制作', artwork: '封面' }
const genders = { male: '男', female: '女', other: '其他', undisclosed: '不便透露' }
const artistProfiles = computed(() => {
  if (props.draft.hasArtistProfiles !== true) return []
  return Object.entries(props.draft.artistProfileUrls ?? {}).flatMap(([id, value]) => {
    try {
      const url = new URL(value)
      return ['https:', 'http:'].includes(url.protocol) && !url.username && !url.password
        ? [{ id, link: url.href }] : []
    } catch { return [] }
  })
})

function optionLabel(labels: Record<string, string>, value?: string | null) {
  return value && Object.hasOwn(labels, value) ? labels[value] : value || '—'
}
</script>

<template>
  <section class="panel summary">
    <h2>送审资料</h2>
    <div class="submission-group">
      <h3>歌曲信息</h3>
      <dl>
        <div><dt>发行歌名</dt><dd>{{ draft.title || '—' }}</dd></div>
        <div><dt>主要艺人</dt><dd>{{ draft.artist || '—' }}</dd></div>
        <div><dt>歌词语言</dt><dd>{{ optionLabel(languages, draft.language) }}</dd></div>
        <div><dt>曲风</dt><dd>{{ optionLabel(genres, draft.genre) }}</dd></div>
        <div><dt>作词署名</dt><dd>{{ draft.lyricist || '—' }}</dd></div>
        <div><dt>作曲署名</dt><dd>{{ draft.composer || '—' }}</dd></div>
        <div><dt>显式内容</dt><dd>{{ draft.explicit === true ? '有' : draft.explicit === false ? '无' : '—' }}</dd></div>
        <div><dt>期望发行日</dt><dd>{{ draft.requestedDate || '—' }}</dd></div>
        <div><dt>是否已有平台艺人主页</dt><dd>{{ draft.hasArtistProfiles === true ? '是' : draft.hasArtistProfiles === false ? '否' : '—' }}</dd></div>
        <div v-for="profile in artistProfiles" :key="profile.id" class="submission-wide submission-profile">
          <dt>{{ channelName(profile.id) }}艺人主页</dt>
          <dd><a class="link" :href="profile.link" target="_blank" rel="noopener noreferrer">{{ profile.link }}</a></dd>
        </div>
        <div class="submission-wide">
          <dt>发行封面</dt>
          <dd>
            <a v-if="cover" class="submission-cover link" :href="cover" target="_blank" rel="noopener noreferrer">
              <img :src="cover" alt="" width="68" height="68" loading="lazy">
              查看封面
            </a>
            <span v-else>暂无封面</span>
          </dd>
        </div>
      </dl>
    </div>
    <div class="submission-group">
      <h3>申请人信息</h3>
      <dl>
        <div><dt>申请人姓名 / 主体名称</dt><dd>{{ draft.applicant || '—' }}</dd></div>
        <div><dt>性别</dt><dd>{{ optionLabel(genders, draft.applicantGender) }}</dd></div>
        <div><dt>联系邮箱</dt><dd>{{ draft.email || '—' }}</dd></div>
        <div><dt>国家或地区</dt><dd>{{ draft.country || '—' }}</dd></div>
      </dl>
    </div>
    <div class="submission-group">
      <h3>版权与发行授权</h3>
      <dl>
        <div><dt>权利来源</dt><dd>{{ optionLabel(rights, draft.rights) }}</dd></div>
        <div><dt>封面权利来源</dt><dd>{{ optionLabel(coverRights, draft.coverRights) }}</dd></div>
        <div><dt>录音权利人</dt><dd>{{ draft.recordingOwner || '—' }}</dd></div>
        <div><dt>词曲权利人</dt><dd>{{ draft.compositionOwner || '—' }}</dd></div>
        <div><dt>AI 参与</dt><dd>{{ draft.aiUses?.map(value => optionLabel(aiUses, value)).join('、') || (draft.aiUses ? '未勾选' : '—') }}</dd></div>
        <div>
          <dt>授权证明</dt>
          <dd><a v-if="evidence" class="link" :href="evidence">下载授权附件</a><span v-else>未上传</span></dd>
        </div>
        <div class="submission-wide">
          <dt>发行授权声明</dt>
          <dd v-if="draft.authorizationVersion">已确认 · 版本 {{ draft.authorizationVersion }}</dd>
          <dd v-else>—</dd>
        </div>
      </dl>
    </div>
    <p v-if="reviewNote" class="quiet submission-note">审核说明为 {{ reviewNote }}</p>
  </section>
</template>

<style scoped>
.submission-group { margin-top: 16px; padding-top: 16px; border-top: 1px solid var(--line); }
.submission-group dl {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 210px), 1fr));
  gap: 13px 20px;
  margin: 12px 0 0;
}
.submission-group dt { margin-bottom: 3px; color: var(--quiet); font-size: .85rem; }
.submission-wide { grid-column: 1 / -1; }
.submission-profile dd { overflow-wrap: anywhere; }
.submission-cover { display: inline-flex; align-items: center; gap: 12px; }
.submission-cover img { border: 1px solid var(--line); border-radius: 6px; object-fit: cover; background: var(--wash); }
.submission-note { margin-top: 16px; overflow-wrap: anywhere; white-space: pre-wrap; }
</style>
