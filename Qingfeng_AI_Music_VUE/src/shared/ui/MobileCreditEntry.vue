<script setup lang="ts">
import { computed } from 'vue'
import { t } from '../i18n'

const props = defineProps<{ authenticated: boolean; balance: number | null }>()
const hasBalance = computed(() => props.authenticated && props.balance !== null)
const label = computed(() => hasBalance.value
  ? `${t('可用积分')} ${props.balance}，${t('充值积分')}` : t('充值积分'))
</script>

<template>
  <RouterLink class="mobile-credit-entry" to="/recharge" :aria-label="label" :title="label">
    <span v-if="hasBalance" class="mobile-credit-balance">
      <strong>{{ balance }}</strong><span>{{ t('积分') }}</span>
    </span>
    <span v-if="hasBalance" class="mobile-credit-divider" aria-hidden="true" />
    <span class="mobile-credit-topup">{{ t('充值') }}</span>
  </RouterLink>
</template>

<style scoped>
.mobile-credit-entry {
  box-sizing:border-box; display:inline-flex; align-items:center; justify-content:center; gap:6px;
  width:max-content; min-width:112px; min-height:44px; padding:5px 10px; flex:none;
  border:1px solid #f2a28c; border-radius:999px; background:linear-gradient(110deg,#fff2ea,#fff8f4);
  color:#30282b; text-decoration:none; white-space:nowrap;
}
.mobile-credit-entry:hover { background:#ffebe1; }
.mobile-credit-entry:focus-visible { outline:2px solid #bf3425; outline-offset:3px; }
.mobile-credit-balance { display:flex; flex-direction:column; align-items:center; flex:none; gap:1px; font-size:10px; line-height:1.1; }
.mobile-credit-balance strong { font-size:15px; font-weight:700; font-variant-numeric:tabular-nums; }
.mobile-credit-balance > span { color:#756268; }
.mobile-credit-divider { flex:none; height:24px; border-left:1px solid #eac6b7; }
.mobile-credit-topup { flex:none; color:#d93e25; font-size:13px; font-weight:750; }
@media(max-width:360px) {
  .mobile-credit-entry { min-width:100px; gap:5px; padding-inline:8px; }
  .mobile-credit-balance strong { font-size:14px; }
  .mobile-credit-topup { font-size:12px; }
}
</style>
