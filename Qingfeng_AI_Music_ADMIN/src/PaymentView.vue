<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { OperationsClient, Payment } from './model'

const props = defineProps<{ client: OperationsClient }>()
const emit = defineEmits<{ expired: [] }>()
const rows = ref<Payment[]>([])
const detail = ref<Payment>()
const query = ref('')
const status = ref('')
const page = ref(0)
const error = ref('')
const pending = ref(false)
const labels: Record<string, string> = { CREATING: '创建中', PENDING: '待支付', PAID: '支付成功',
  FAILED: '支付失败', CANCELLED: '已取消', EXPIRED: '已过期', REFUNDED: '已退款', PARTIALLY_REFUNDED: '部分退款' }
const code = (value: string) => labels[value] ?? value
const date = (value: string) => new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
const money = (row: Payment) => new Intl.NumberFormat('zh-CN', { style: 'currency', currency: row.currency }).format(row.amount)

async function load(nextPage: number) {
  pending.value = true; error.value = ''
  try { rows.value = await props.client.payments(query.value.trim(), status.value, nextPage); page.value = nextPage; detail.value = undefined }
  catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else error.value = cause instanceof Error ? cause.message : '无法读取支付订单'
  } finally { pending.value = false }
}
onMounted(() => void load(0))
</script>

<template>
  <header class="page-head"><h1>支付订单</h1></header>
  <section class="panel">
    <form class="tools" @submit.prevent="load(0)">
      <input v-model="query" maxlength="64" aria-label="订单号或用户编号" placeholder="订单号或用户编号">
      <select v-model="status" aria-label="支付状态"><option value="">全部状态</option>
        <option v-for="(label, key) in labels" :key="key" :value="key">{{ label }}</option></select>
      <button class="button" :disabled="pending">查询</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div class="table-wrap"><table><thead><tr><th>订单</th><th>用户编号</th><th>渠道</th><th>金额</th><th>支付状态</th><th>创建时间</th><th>操作</th></tr></thead>
      <tbody><tr v-for="row in rows" :key="row.orderId"><td class="identifier">{{ row.orderId }}</td><td class="identifier">{{ row.userId }}</td>
        <td>{{ row.channel }}</td><td>{{ money(row) }}</td><td><span class="tag" :class="row.status.toLowerCase()">{{ code(row.status) }}</span></td>
        <td>{{ date(row.createdAt) }}</td><td><button class="plain link" @click="detail = row">查看</button></td></tr></tbody></table></div>
    <p v-if="!rows.length && !error" class="empty">{{ pending ? '正在读取…' : '暂无符合条件的支付订单。' }}</p>
    <footer class="pager"><button class="button" :disabled="!page || pending" @click="load(page - 1)">上一页</button>
      <span>第 {{ page + 1 }} 页</span><button class="button" :disabled="rows.length < 20 || pending" @click="load(page + 1)">下一页</button></footer>
  </section>
  <section v-if="detail" class="panel summary">
    <div class="panel-head"><h2>支付详情</h2><button class="plain" @click="detail = undefined">关闭</button></div>
    <dl><dt>订单号</dt><dd>{{ detail.orderId }}</dd><dt>订单金额</dt><dd>{{ money(detail) }}</dd>
    <dt>渠道状态</dt><dd>{{ code(detail.status) }}</dd><dt>失败代码</dt><dd>{{ detail.failureCode || '—' }}</dd></dl>
  </section>
</template>
