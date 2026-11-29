<script setup lang="ts">
import { computed } from 'vue'
import { channelName, type DistributionDraft, type SubmissionComparison } from './model'

const props = defineProps<{
  comparison: SubmissionComparison; draft: DistributionDraft; orderId: string; revision: number
  cover?: string | null; evidence?: string | null
}>()

const fields: [keyof DistributionDraft, string][] = [
  ['title', '发行歌名'], ['artist', '主要艺人'], ['language', '歌词语言'], ['genre', '曲风'],
  ['lyricist', '作词署名'], ['composer', '作曲署名'], ['explicit', '显式内容'], ['requestedDate', '期望发行日'],
  ['hasArtistProfiles', '已有平台艺人主页'], ['artistProfileUrls', '平台艺人主页'],
  ['applicant', '申请主体'], ['applicantGender', '性别'], ['email', '联系邮箱'], ['country', '国家或地区'],
  ['rights', '权利来源'], ['coverRights', '封面权利来源'], ['recordingOwner', '录音权利人'],
  ['compositionOwner', '词曲权利人'], ['aiUses', 'AI 参与'], ['authorizationVersion', '授权声明版本'],
]
const labels: Record<string, string> = {
  zh: '中文', en: '英文', instrumental: '纯音乐', pop: '流行', rock: '摇滚', electronic: '电子',
  'hip-hop': '嘻哈', other: '其他', owned: '自有', licensed: '第三方授权', cover: '翻唱或改编',
  writing: '词曲', voice: '人声', production: '制作', artwork: '封面', male: '男', female: '女', undisclosed: '不便透露',
}
const codedFields = new Set<keyof DistributionDraft>(['language', 'genre', 'rights', 'coverRights', 'applicantGender'])
function display(key: keyof DistributionDraft, value: DistributionDraft[keyof DistributionDraft]) {
  if (typeof value === 'boolean') return key === 'explicit' ? (value ? '有' : '无') : (value ? '是' : '否')
  if (Array.isArray(value)) return [...value].sort().map(code => labels[code] ?? code).join('、') || '未勾选'
  if (value && typeof value === 'object') return Object.entries(value).filter(([, url]) => url).sort(([a], [b]) => a.localeCompare(b))
    .map(([id, url]) => channelName(id) + ' ' + url).join('\n') || '—'
  return value ? (codedFields.has(key) ? labels[value] ?? value : value) : '—'
}

type Change = { field: string; before: string; after: string; beforeUrl?: string; afterUrl?: string }
const changes = computed(() => {
  const prior = props.comparison
  const rows: Change[] = fields.map(([key, field]) => ({
    field, before: display(key, prior.previousDraft[key]), after: display(key, props.draft[key]),
  })).filter(row => row.before !== row.after)
  const attachment = (field: string, kind: 'COVER' | 'EVIDENCE', before: boolean, after?: string | null) => ({
    field, before: before ? '查看旧文件' : '未上传', after: after ? '查看新文件' : '已移除',
    beforeUrl: before ? '/api/admin/distribution/orders/' + encodeURIComponent(props.orderId)
      + '/comparison/files/' + kind + '?submission=' + props.revision : undefined,
    afterUrl: after || undefined,
  })
  if (prior.coverChanged) rows.push(attachment('发行封面', 'COVER', prior.previousCover, props.cover))
  if (prior.evidenceChanged) rows.push(attachment('授权证明', 'EVIDENCE', prior.previousEvidence, props.evidence))
  return rows
})
</script>

<template>
  <section class="panel submission-diff">
    <h2>补件前后对比</h2>
    <p class="quiet">提交版本 {{ comparison.previousRevision }} → {{ revision }}</p>
    <div v-if="changes.length" class="table-wrap">
      <table>
        <thead><tr><th scope="col">资料项</th><th scope="col">补件前</th><th scope="col">补件后</th></tr></thead>
        <tbody>
          <tr v-for="row in changes" :key="row.field">
            <th scope="row">{{ row.field }}</th>
            <td><a v-if="row.beforeUrl" :href="row.beforeUrl" class="link" target="_blank" rel="noopener noreferrer">{{ row.before }}</a>
              <template v-else>{{ row.before }}</template></td>
            <td><a v-if="row.afterUrl" :href="row.afterUrl" class="link" target="_blank" rel="noopener noreferrer">{{ row.after }}</a>
              <template v-else>{{ row.after }}</template></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else class="quiet">两次提交的资料和附件一致。</p>
  </section>
</template>

<style scoped>
.submission-diff { margin-bottom: 14px; }
.submission-diff table { table-layout: fixed; }
.submission-diff th:first-child { width: 26%; }
.submission-diff tbody th { text-align: start; vertical-align: top; }
.submission-diff td { white-space: pre-wrap; vertical-align: top; overflow-wrap: anywhere; }
.submission-diff td:last-child { background: var(--wash); }
</style>
