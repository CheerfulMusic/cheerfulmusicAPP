<script setup lang="ts">
import { computed } from 'vue'
import { locale } from '../../../shared/i18n'

const en = computed(() => locale.value === 'en')
const plans = [
  { zh: '基础会员', en: 'Basic', quarterlyPrice: '$28.22', credits: 100 },
  { zh: '创作会员', en: 'Creator', quarterlyPrice: '$73.82', credits: 300 },
  { zh: '进阶会员', en: 'Advanced', quarterlyPrice: '$142.22', credits: 700 },
]
</script>

<template>
  <section class="p-width home-quarterly" aria-labelledby="home-quarterly-title">
    <h2 id="home-quarterly-title">{{ en ? 'Quarterly membership' : '季度会员套餐' }}</h2>
    <p>{{ en ? 'Save 5% on three months. One-time payment.' : '三个月总价打 95 折，一次性付款。' }}</p>
    <ul>
      <li v-for="plan in plans" :key="plan.en">
        <h3>{{ en ? plan.en : plan.zh }}</h3>
        <strong>{{ plan.quarterlyPrice }}</strong>
        <span>{{ en ? ' / 3 months' : ' / 3 个月' }}</span>
        <p>{{ en ? `${plan.credits} credits per month` : `每月 ${plan.credits} 积分` }}</p>
      </li>
    </ul>
    <RouterLink class="p-button" to="/recharge#membership-passes">
      {{ en ? 'View quarterly passes' : '查看季度套餐' }}
    </RouterLink>
  </section>
</template>

<style scoped>
.home-quarterly { padding-block: 32px 48px; }
.home-quarterly ul {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 16px;
  padding: 0;
  margin: 20px 0;
  list-style: none;
}
.home-quarterly li { padding: 16px; border: 1px solid var(--line); border-radius: 12px; }
.home-quarterly h3 { margin-block: 0 8px; }
</style>
