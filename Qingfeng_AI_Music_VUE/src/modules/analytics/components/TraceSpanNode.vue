<script setup lang="ts">
import { locale } from '../../../shared/i18n'
import type { TraceSpan } from '../api/traces'
export interface SpanNode { span: TraceSpan; children: SpanNode[] }
defineProps<{ node: SpanNode }>()
const tr = (zh: string, en: string) => locale.value === 'en' ? en : zh
</script>
<template>
  <li>
    <details :open="node.children.length === 0">
      <summary><strong>{{ node.span.name }}</strong> <span>{{ node.span.kind }} · {{ node.span.durationMs.toLocaleString(locale, { maximumFractionDigits: 3 }) }} ms · +{{ node.span.startOffsetMs.toLocaleString(locale, { maximumFractionDigits: 3 }) }} ms · {{ node.span.status }}</span></summary>
      <p v-if="node.span.sqlFingerprint">{{ tr('查询指纹', 'Query fingerprint') }}: {{ node.span.sqlFingerprint }}</p>
      <p v-if="node.span.attempt != null">{{ tr('执行次数', 'Attempt') }}: {{ node.span.attempt }} · {{ tr('排队等待', 'Queue wait') }}: {{ ((node.span.queueUs ?? 0) / 1000).toLocaleString(locale, { maximumFractionDigits: 3 }) }} ms · {{ node.span.taskResult }}</p>
      <pre v-if="node.span.sql">{{ node.span.sql }}</pre>
      <p v-if="node.span.instanceId">{{ tr('实例', 'Instance') }}: {{ node.span.instanceId }}</p>
      <p v-if="!node.children.length">{{ tr('数据库耗时为客户端调用耗时；子步骤可能并行。', 'Database timing is client-side; child steps may overlap.') }}</p>
      <ul v-if="node.children.length"><TraceSpanNode v-for="child in node.children" :key="child.span.id" :node="child" /></ul>
    </details>
  </li>
</template>
<style scoped>
li { margin: 6px 0; } summary { cursor: pointer; overflow-wrap: anywhere; } summary span, p { color: #82736e; font-size: 12px; } p { margin: 5px 0; } ul { padding-left: 22px; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; padding: 8px; border-radius: 6px; background: #f7f1ed; }
</style>
