<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import { distributionQueueLink, distributionTodoLabels, paymentIssueLabels,
  type DistributionTodos, type Employee, type OperationsClient, type PaymentTodos } from './model'

const props = defineProps<{ client: OperationsClient; employee: Employee }>()
const emit = defineEmits<{ expired: [] }>()
const release = ref<DistributionTodos>()
const finance = ref<PaymentTodos>()
const releaseError = ref('')
const financeError = ref('')
const loading = ref(false)

function problem(cause: unknown, fallback: string) {
  if (cause instanceof RequestError && cause.status === 401) {
    emit('expired')
    return ''
  }
  return cause instanceof RequestError && cause.status === 404 ? fallback
    : cause instanceof Error ? cause.message : '暂时无法读取，请刷新重试。'
}
async function refresh() {
  loading.value = true
  releaseError.value = financeError.value = ''
  await Promise.all([
    props.employee.canReviewDistribution && props.client.distributionTodos().then(value => { release.value = value })
      .catch(cause => { release.value = undefined; releaseError.value = problem(cause, '当前环境尚未启用发行审核。') }),
    props.employee.canViewPayments && props.client.paymentTodos().then(value => { finance.value = value })
      .catch(cause => { finance.value = undefined; financeError.value = problem(cause, '当前环境尚未启用正式发行收款。') }),
  ])
  loading.value = false
}
onMounted(refresh)
</script>

<template>
  <section v-if="employee.canReviewDistribution || employee.canViewPayments" class="panel todo-panel" :aria-busy="loading">
    <div class="panel-head">
      <h2>全球发行待办</h2>
      <button class="button" type="button" :disabled="loading" @click="refresh">刷新待办</button>
    </div>
    <p v-if="employee.distributionAcceptance" class="quiet">本地发行验收数据</p>
    <section v-if="employee.canReviewDistribution" class="todo-group">
      <h3>发行处理</h3>
      <p v-if="releaseError" class="quiet" role="status">{{ releaseError }}</p>
      <div v-else class="todo-grid">
        <a v-for="(label, stage) in distributionTodoLabels" :key="stage" :href="distributionQueueLink(stage)"
          class="todo-card"><span>{{ label }}</span><strong>{{ release ? (release.queues[stage] ?? 0) : '—' }}</strong></a>
        <a href="#delivery-failures" class="todo-card"><span>平台投递失败</span><strong>{{ release?.failedDeliveries ?? '—' }}</strong></a>
      </div>
    </section>
    <section v-if="employee.canViewPayments" class="todo-group">
      <h3>支付异常</h3>
      <p v-if="financeError" class="quiet" role="status">{{ financeError }}</p>
      <div v-else class="todo-grid">
        <a v-for="(label, issue) in paymentIssueLabels" :key="issue" :href="'#payments?issue=' + issue"
          class="todo-card"><span>{{ label }}</span><strong>{{ finance?.[issue] ?? '—' }}</strong></a>
      </div>
    </section>
  </section>
</template>

<style scoped>
.todo-panel { margin-bottom: 16px; }
.todo-group { padding: 4px 18px 18px; }
.todo-group h3 { margin-bottom: 9px; }
.todo-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(143px, 1fr)); gap: 8px; }
.todo-card { display: grid; gap: 8px; border: 1px solid var(--line); border-radius: 8px; padding: 11px 12px; }
.todo-card:hover { border-color: var(--accent); }
.todo-card strong { font-size: 1.6rem; line-height: 1; font-variant-numeric: tabular-nums; }
</style>
