<script setup lang="ts">
import type { SummitReward } from './rewards'
import { formatDate, t } from '../../shared/i18n'
import NavIcon from '../../shared/ui/NavIcon.vue'
defineProps<{ reward: SummitReward; busy?: boolean }>()
defineEmits<{ pickup: [] }>()
</script>
<template>
  <article class="summit-gift" :class="{ claimed: reward.state === 'CLAIMED' }" :aria-label="t('熊猫挂件领取凭证')">
    <div class="gift-info">
      <span class="gift-panda" role="img" :aria-label="t('峰会熊猫挂件')" />
      <div class="gift-copy">
        <p class="gift-state">{{ t(reward.state === 'CLAIMED' ? '已领取' : reward.claimOpen ? '待领取' : '领取期已结束') }}</p>
        <h3>{{ t('峰会熊猫挂件') }}</h3>
        <p>{{ reward.claimedAt ? formatDate(reward.claimedAt) : t('现场凭码领取 1 个') }}</p>
      </div>
      <span class="gift-number">{{ reward.badgeNumber }}</span>
    </div>
    <p class="gift-location"><span>{{ t('领取地点') }}</span><strong lang="en">Booth 517</strong></p>
    <div v-if="reward.state === 'AWARDED' && reward.claimOpen" class="gift-action">
      <button class="button creation-primary" type="button" :disabled="busy" @click="$emit('pickup')">
        {{ t(busy ? '正在获取领取码…' : '出示熊猫领取码') }} <NavIcon name="arrow" />
      </button>
    </div>
  </article>
</template>
<style scoped>
.summit-gift { border:1px solid #efcfc4; border-radius:11px; background:#fff6ee; color:#231e23; overflow:hidden; text-align:left; }
.gift-info { display:flex; align-items:center; gap:12px; padding:13px; }
.gift-panda { flex:none; width:68px; aspect-ratio:1; border-radius:7px; background:#fff url('/media/summit-panda.jpg') 50% 33.65% / 284% auto no-repeat; }
.gift-copy { flex:1; min-width:0; }
.gift-copy h3 { font-size:17px; line-height:1.35; margin:3px 0; }
.gift-copy p { margin:0; font-size:12px; color:#66574f; overflow-wrap:anywhere; }
.gift-copy .gift-state { color:#ba3022; font-weight:650; }
.gift-state::before { content:'●'; margin-right:5px; font-size:8px; vertical-align:middle; }
.gift-number { max-width:100px; flex:none; padding-left:10px; border-left:1px dashed #efcfc4; font-size:12px; color:#a53125; overflow-wrap:anywhere; font-variant-numeric:tabular-nums; }
.gift-location { display:flex; flex-wrap:wrap; align-items:baseline; gap:6px 10px; margin:0; padding:0 13px 12px; color:#66574f; font-size:13px; }
.gift-location strong { color:#a53125; font-size:17px; font-weight:700; }
.gift-action { border-top:1px dashed #efcfc4; padding:10px 12px 12px; }
.gift-action button { width:100%; display:flex; justify-content:center; align-items:center; gap:9px; min-height:44px; background:#cf3423; color:#fff; border:0; border-radius:8px; font-size:15px; font-weight:650; }
.gift-action :deep(svg) { width:16px; height:16px; }
.claimed { border-color:#e5e0dc; background:#f8f7f6; }
.claimed .gift-state { color:#5e565c; }
@media(max-width:520px) { .gift-info { padding:10px; gap:9px; } .gift-panda { width:56px; } .gift-number { max-width:83px; font-size:11px; } }
</style>
