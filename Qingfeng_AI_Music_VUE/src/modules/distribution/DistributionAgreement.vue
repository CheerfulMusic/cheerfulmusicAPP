<script setup lang="ts">
import { computed } from 'vue'
import { copy, type Order } from './api'
import { agreementPaidAt } from './service-agreement'
import sections from './agreement-2026-11-27.json'

const props = defineProps<{ order?: Order; rightsOnly?: boolean }>()
const confirmedAt = computed(() => agreementPaidAt(props.order))
const date = computed(() => {
  if (!confirmedAt.value) return copy('付款成功后生成', 'Recorded when payment succeeds')
  return new Intl.DateTimeFormat('en-GB', {
    dateStyle: 'short', timeStyle: 'medium', timeZone: 'Asia/Shanghai',
  }).format(new Date(confirmedAt.value)) + ' (UTC+08:00)'
})
</script>

<template>
  <details class="distribution-divider agreement">
    <summary>{{ rightsOnly ? copy('查看发行授权条款', 'View distribution authorization')
      : copy('音乐作品发行服务协议', 'Music Distribution Service Agreement') }}</summary>
    <article lang="en" :aria-label="'Music Distribution Service Agreement'" tabindex="0">
      <template v-if="!rightsOnly">
        <h3>Music Distribution Service Agreement</h3>
        <p>Effective Date: <time v-if="confirmedAt" :datetime="confirmedAt">{{ date }}</time><span v-else>{{ date }}</span></p>
        <p>Service Provider: CHEERFUL MUSIC LIMITED<br>
          Company Number: 14502629 | Registered in England and Wales<br>
          Registered Office: Room 131 Chiswick Park, 566 Chiswick High Street, London, England, W4 5YA</p>
      </template>
      <section v-for="section in (rightsOnly ? sections.slice(2, 3) : sections)" :key="section.title">
        <h4>{{ section.title }}</h4>
        <p v-for="paragraph in section.paragraphs" :key="paragraph">{{ paragraph }}</p>
      </section>
      <template v-if="!rightsOnly">
        <p>[End of Agreement. Signature section follows.]</p>
        <p>Service Provider: CHEERFUL MUSIC LIMITED<br>
          Signature: ______________________________<br>
          Date: <time v-if="confirmedAt" :datetime="confirmedAt">{{ date }}</time><span v-else>{{ date }}</span></p>
        <p>User: {{ order?.draft.applicant || '【User’s Name】' }}<br>
          Signature: ______________________________<br>
          Date: <time v-if="confirmedAt" :datetime="confirmedAt">{{ date }}</time><span v-else>{{ date }}</span></p>
      </template>
    </article>
  </details>
</template>

<style scoped>
.agreement summary { cursor: pointer; font-weight: 600; }
.agreement article {
  max-height: min(55vh, 32rem);
  overflow: auto;
  margin-top: 0.75rem;
  padding: 1rem;
  border: 1px solid currentColor;
  border-radius: 0.5rem;
  font-size: 0.875rem;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.agreement h4 { margin: 1rem 0 0.5rem; }
.agreement p { margin: 0.5rem 0; }
</style>
