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
      <summary><strong>{{ node.span.name }}</strong> <span>{{ node.span.kind }} · {{ node.span.durationMs }} ms · +{{ node.span.startOffsetMs }} ms · {{ node.span.status }}</span></summary>
      <p v-if="!node.children.length">{{ tr('数据库耗时为客户端调用耗时；子步骤可能并行。', 'Database timing is client-side; child steps may overlap.') }}</p>
      <ul v-if="node.children.length"><TraceSpanNode v-for="child in node.children" :key="child.span.id" :node="child" /></ul>
    </details>
  </li>
</template>
<style scoped>
li { margin: 6px 0; } summary { cursor: pointer; overflow-wrap: anywhere; } summary span, p { color: #82736e; font-size: 12px; } p { margin: 5px 0; } ul { padding-left: 22px; }
</style>
