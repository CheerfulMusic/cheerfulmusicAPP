<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RequestError } from './client'
import { channelName, move, type ChannelSettings, type OperationsClient } from './model'

const props = defineProps<{ client: OperationsClient }>()
const emit = defineEmits<{ expired: [] }>()
const saved = ref<ChannelSettings>()
const rows = ref<{ id: string; enabled: boolean; price: string; usdPrice: string | null; recipient: string }[]>([])
const busy = ref(false)
const error = ref('')
const notice = ref('')
const conflict = ref(false)
const amount = (value: string) => /^(?:0|[1-9]\d{0,3})(?:\.\d{1,2})?$/.test(value)
  ? Math.round(Number(value) * 100) : 0
const payload = computed(() => rows.value.map(({ id, enabled, price, usdPrice, recipient }) => ({
  id, enabled, priceMinor: amount(price), recipient: recipient.trim(),
  usdPriceMinor: usdPrice === null ? null : amount(usdPrice),
})))
const dirty = computed(() => saved.value?.channels.some((before, index) => {
  const after = payload.value[index]
  return !after || before.id !== after.id || before.enabled !== after.enabled
    || before.priceMinor !== after.priceMinor || (before.usdPriceMinor ?? null) !== after.usdPriceMinor
    || before.recipient !== after.recipient
}) ?? false)
const enabled = computed(() => rows.value.filter(row => row.enabled).length)

function apply(settings: ChannelSettings) {
  saved.value = settings
  rows.value = settings.channels.map(row => ({
    id: row.id, enabled: row.enabled, price: (row.priceMinor / 100).toFixed(2),
    usdPrice: row.usdPriceMinor == null ? null : (row.usdPriceMinor / 100).toFixed(2), recipient: row.recipient,
  }))
  conflict.value = false
}
function fail(cause: unknown) {
  if (cause instanceof RequestError) {
    if (cause.status === 401) { emit('expired'); return }
    if (cause.status === 409) conflict.value = true
    if (cause.status === 404) { error.value = '当前环境尚未启用全球发行。'; return }
  }
  error.value = cause instanceof Error ? cause.message : '操作失败，请重试。'
}
async function load() {
  if (dirty.value && !window.confirm('重新读取会丢弃当前编辑。继续？')) return
  busy.value = true
  error.value = notice.value = ''
  try { apply(await props.client.channels()) }
  catch (cause) { fail(cause) }
  finally { busy.value = false }
}
async function save() {
  if (!saved.value || busy.value || !dirty.value || conflict.value) return
  if (payload.value.some(row => !row.priceMinor)) {
    error.value = '请填写 ¥0.01 至 ¥9999.99 的发行单价，最多保留两位小数。'
    return
  }
  if (payload.value.some(row => row.usdPriceMinor === 0)) {
    error.value = '请填写 US$0.01 至 US$9999.99 的发行单价，最多保留两位小数。'
    return
  }
  if (!enabled.value && !window.confirm('保存后前台暂时无法创建新的发行订单。确认停用全部渠道？')) return
  busy.value = true
  error.value = notice.value = ''
  try {
    apply(await props.client.saveChannels(saved.value.revision, payload.value))
    notice.value = '渠道配置已保存。'
  } catch (cause) { fail(cause) }
  finally { busy.value = false }
}

onMounted(() => void load())
</script>

<template>
  <form @submit.prevent="save">
    <header class="page-head">
      <h1>渠道管理</h1>
      <div class="actions">
        <button type="button" class="button" :disabled="busy" @click="load">重新读取</button>
        <button type="submit" class="button primary" :disabled="busy || !dirty || conflict">保存配置</button>
      </div>
    </header>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <p v-if="!saved && busy" class="panel empty">正在读取渠道…</p>
    <section v-if="saved" class="panel">
      <div class="panel-head">
        <h2>发行平台</h2>
        <span class="quiet">{{ enabled }} / {{ rows.length }} 个启用</span>
      </div>
      <div class="panel-meta">排序、启停和价格应用于新订单。默认邮箱会预填到人工投递表单。</div>
      <div class="table-wrap">
        <table>
          <thead><tr><th>顺序</th><th>平台</th><th>前台可选</th><th>单价（美元）</th><th>微信支付单价（人民币）</th><th>默认投递邮箱</th></tr></thead>
          <tbody>
            <tr v-for="(row, index) in rows" :key="row.id">
              <td class="channel-order">
                <span>{{ index + 1 }}</span>
                <button type="button" class="icon-button" :aria-label="channelName(row.id) + '上移'"
                  :disabled="busy || index === 0" @click="rows = move(rows, index, index - 1)">↑</button>
                <button type="button" class="icon-button" :aria-label="channelName(row.id) + '下移'"
                  :disabled="busy || index === rows.length - 1" @click="rows = move(rows, index, index + 1)">↓</button>
              </td>
              <td><strong>{{ channelName(row.id) }}</strong></td>
              <td><label class="channel-status">
                <input v-model="row.enabled" type="checkbox" :aria-label="channelName(row.id) + '启用'" :disabled="busy">
                {{ row.enabled ? '已启用' : '已停用' }}
              </label></td>
              <td><input v-if="row.usdPrice !== null" v-model.trim="row.usdPrice" class="channel-price"
                inputmode="decimal" maxlength="7" required :aria-label="channelName(row.id) + '美元单价'" :disabled="busy">
                <span v-else>—</span></td>
              <td><input v-model.trim="row.price" class="channel-price" inputmode="decimal" maxlength="7" required
                :aria-label="channelName(row.id) + '微信支付人民币单价'" :disabled="busy"></td>
              <td><input v-model.trim="row.recipient" class="channel-email" type="email" maxlength="320" placeholder="选填"
                :aria-label="channelName(row.id) + '默认投递邮箱'" :disabled="busy"></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="panel-meta quiet">
        {{ saved.revision ? '配置版本 ' + saved.revision : '初始配置' }}
        <span v-if="saved.updatedAt">{{ new Date(saved.updatedAt).toLocaleString('zh-CN') }}</span>
      </div>
    </section>
  </form>
</template>

<style scoped>
.channel-order, .channel-status { white-space: nowrap; }
.channel-order span { margin-right: .45rem; font-variant-numeric: tabular-nums; }
.channel-status input { vertical-align: middle; accent-color: var(--accent); }
.channel-price, .channel-email { padding: 8px 10px; border: 1px solid var(--line); border-radius: 6px; background: white; }
.channel-price { width: 85px; font-variant-numeric: tabular-nums; }
.channel-email { width: min(240px, 35vw); min-width: 165px; }
</style>
