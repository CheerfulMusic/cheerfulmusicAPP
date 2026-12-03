<script setup lang="ts">
import { nextTick, ref } from 'vue'
import { useRouter } from 'vue-router'
import { copy as c } from './api'

const props = defineProps<{ orderId: string; image: string }>()
const router = useRouter()
const copied = ref(false)
const manualLink = ref('')
const linkField = ref<HTMLInputElement>()

async function copyOrderLink() {
  const path = router.resolve({ name: 'distribution-apply', params: { id: props.orderId } }).href
  const link = new URL(path, window.location.origin).href
  try {
    await navigator.clipboard.writeText(link)
    copied.value = true
    manualLink.value = ''
  } catch {
    copied.value = false
    manualLink.value = link
    await nextTick()
    linkField.value?.focus()
    linkField.value?.select()
  }
}
</script>

<template>
  <figure class="distribution-wechat-qr">
    <img :src="image" width="288" height="288" :alt="c('本订单的微信支付二维码', 'WeChat Pay QR code for this order')">
    <figcaption>{{ c('用付款手机的微信扫一扫。若正在这部手机上浏览，复制订单链接，在另一块屏幕上登录同一账号、打开链接，点「微信支付」显示付款码。', 'Scan with WeChat on the phone you use to pay. If you’re browsing on that phone, copy the order link. Open it on another screen, sign in to the same account, and select WeChat Pay to display the code.') }}</figcaption>
    <button type="button" class="distribution-button" @click="copyOrderLink">{{ c('复制订单链接', 'Copy order link') }}</button>
    <span v-if="copied" role="status">{{ c('订单链接已复制', 'Order link copied') }}</span>
    <label v-if="manualLink">{{ c('请手动复制订单链接', 'Copy this order link manually') }}
      <input ref="linkField" type="text" readonly :value="manualLink">
    </label>
  </figure>
</template>
