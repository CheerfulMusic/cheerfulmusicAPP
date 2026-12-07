<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { ChannelSnapshot } from './model'

const props = defineProps<{ read: () => Promise<ChannelSnapshot> }>()
const emit = defineEmits<{ expired: [] }>()
const snapshot = ref<ChannelSnapshot>()
const filter = ref('')
const loading = ref(false)
const error = ref('')
const now = ref(Date.now())
const channels = computed(() => [...new Set(snapshot.value?.metrics.map(row => row.channel))].sort())
const rows = computed(() => snapshot.value?.metrics.filter(row => !filter.value || row.channel === filter.value) ?? [])
const sources = { manual: '后台核对', vendor: '供应商 API', prometheus: '监控指标' }
function state(row: ChannelSnapshot['metrics'][number]) {
  if (row.collectionFailed) return row.value === null ? '采集失败' : '采集失败（上次值）'
  if (!row.observedAt || row.value === null) return '未确认'
  return now.value - Date.parse(row.observedAt) > row.maxAgeSeconds * 1000 ? '数据过期' : '已更新'
}
async function load() {
  loading.value = true
  error.value = ''
  try {
    snapshot.value = await props.read()
    now.value = Date.now()
  } catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    error.value = '读取快照失败，请重试'
  } finally { loading.value = false }
}
onMounted(load)
</script>

<template>
  <header class="page-head"><h1>外部渠道监控</h1><button :disabled="loading" @click="load">刷新快照</button></header>
  <section class="panel">
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="snapshot?.status === 'not_configured'">尚未配置采集快照。</p>
    <p v-else-if="snapshot?.status === 'unavailable'">快照不可用，请检查采集任务。</p>
    <template v-else-if="snapshot">
      <label>渠道 <select v-model="filter"><option value="">全部</option><option v-for="channel in channels" :key="channel">{{ channel }}</option></select></label>
      <p v-if="!rows.length">没有指标。</p>
      <div v-else class="table-wrap">
        <table>
          <thead><tr><th>渠道</th><th>指标</th><th>数值</th><th>来源</th><th>核对时间</th><th>状态</th></tr></thead>
          <tbody>
            <tr v-for="row in rows" :key="row.channel + '/' + row.metric">
              <td>{{ row.channel }}</td><td>{{ row.metric }}</td>
              <td>{{ row.value === null ? '—' : row.value.toLocaleString() + ' ' + row.unit }}</td>
              <td>{{ sources[row.source] }}</td>
              <td>{{ row.observedAt ? new Date(row.observedAt).toLocaleString() : '—' }}</td>
              <td>{{ state(row) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
  </section>
</template>

<style scoped>
.table-wrap { overflow-x: auto; margin-top: 0.75rem; }
table { width: 100%; border-collapse: collapse; }
th, td { padding: 0.5rem; text-align: left; border-bottom: 1px solid #ddd; white-space: nowrap; }
</style>
