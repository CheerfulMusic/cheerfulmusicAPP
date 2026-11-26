<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import { channelName, orderLink, type FailedDeliveryPage, type OperationsClient } from './model'

const props = defineProps<{ client: OperationsClient }>()
const emit = defineEmits<{ expired: [] }>()
const result = ref<FailedDeliveryPage>()
const page = ref(0)
const loading = ref(false)
const error = ref('')

function waiting(value: string | null) {
  if (!value) return '时间未记录'
  const minutes = Math.max(0, Math.floor((Date.now() - Date.parse(value)) / 60_000))
  if (minutes < 60) return minutes ? minutes + ' 分钟' : '不足 1 分钟'
  const hours = Math.floor(minutes / 60)
  return hours < 24 ? hours + ' 小时' : Math.floor(hours / 24) + ' 天 ' + hours % 24 + ' 小时'
}

async function load(next: number) {
  loading.value = true
  error.value = ''
  try {
    result.value = await props.client.failedDeliveries(next)
    page.value = next
  } catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else error.value = cause instanceof RequestError && cause.status === 404 ? '当前环境尚未启用发行审核。'
      : cause instanceof Error ? cause.message : '暂时无法读取投递失败列表。'
  } finally { loading.value = false }
}
onMounted(() => load(0))
</script>

<template>
  <header class="page-head">
    <h1>平台投递失败</h1>
    <button class="button" :disabled="loading" @click="load(0)">刷新列表</button>
  </header>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <section class="panel" :aria-busy="loading">
    <div class="table-wrap">
      <table>
        <thead><tr><th>歌曲和订单</th><th>失败平台</th><th>失败原因</th><th>等待时长</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="row in result?.items" :key="row.orderId + ':' + row.platform">
            <td><strong>{{ row.title || '未命名歌曲' }}</strong><small class="quiet identifier">{{ row.orderId }}</small></td>
            <td>{{ channelName(row.platform) }}</td>
            <td>{{ row.reason || '未记录' }}</td>
            <td :title="row.failedAt ? new Date(row.failedAt).toLocaleString('zh-CN') : undefined">{{ waiting(row.failedAt) }}</td>
            <td><a class="link" :href="orderLink('distribution', row.orderId, { platform: row.platform })">处理 {{ channelName(row.platform) }}</a></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="!result?.items.length && !error" class="empty">{{ loading ? '正在读取…' : '暂无待处理的平台投递失败。' }}</p>
    <footer v-if="page || result?.hasMore" class="pager">
      <button class="button" :disabled="!page || loading" @click="load(page - 1)">上一页</button>
      <span>第 {{ page + 1 }} 页</span>
      <button class="button" :disabled="!result?.hasMore || loading" @click="load(page + 1)">下一页</button>
    </footer>
  </section>
</template>

<style scoped>
small { display: block; margin-top: 4px; }
</style>
