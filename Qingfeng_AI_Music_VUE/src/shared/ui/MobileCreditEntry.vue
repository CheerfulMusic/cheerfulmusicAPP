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
  width:122px; min-width:0; min-height:44px; padding:6px 8px; flex:none;
  border:1px solid #f2a28c; border-radius:999px; background:linear-gradient(110deg,#fff2ea,#fff8f4);
  color:#30282b; text-decoration:none; white-space:nowrap;
}
.mobile-credit-entry:hover { background:#ffebe1; }
.mobile-credit-entry:focus-visible { outline:2px solid #bf3425; outline-offset:3px; }
.mobile-credit-balance { display:flex; align-items:baseline; gap:3px; min-width:0; font-size:10px; }
.mobile-credit-balance strong { overflow:hidden; text-overflow:ellipsis; font-size:13px; font-weight:650; font-variant-numeric:tabular-nums; }
.mobile-credit-balance > span { flex:none; }
.mobile-credit-divider { flex:none; height:16px; border-left:1px solid #eac6b7; }
.mobile-credit-topup { flex:none; color:#d93e25; font-size:14px; font-weight:750; }
@media(max-width:360px) {
  .mobile-credit-entry { width:106px; gap:4px; padding-inline:6px; }
  .mobile-credit-balance { font-size:9px; gap:2px; }
  .mobile-credit-balance strong { font-size:11px; }
  .mobile-credit-topup { font-size:12px; }
}
</style>
