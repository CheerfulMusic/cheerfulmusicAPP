<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { MembershipFinanceClient, MembershipRecoveryCase } from './model'
const props=defineProps<{client:MembershipFinanceClient}>()
const emit=defineEmits<{expired:[]}>()
const items=ref<MembershipRecoveryCase[]>([]),selected=ref<MembershipRecoveryCase>()
const kind=ref('INBOX'),page=ref(0),more=ref(false),busy=ref(false),note=ref(''),remote=ref(''),error=ref(''),notice=ref('')
const closeUnpaid=ref(false)
async function operate(action:()=>Promise<void>) {
  if(busy.value)return
  busy.value=true;error.value='';notice.value=''
  try {await action()} catch(e) {
    if(e instanceof RequestError && e.status===401)emit('expired')
    error.value=e instanceof RequestError && e.status===409?'记录已更新或渠道凭据未通过核验，请刷新后核对。':'操作未完成，请核对权限和渠道记录后重试。'
  } finally {busy.value=false}
}
async function load(next=0) {
  const data=await props.client.recovery!(kind.value,next)
  items.value=data.items;more.value=data.hasMore;page.value=next;selected.value=undefined;note.value='';remote.value=''
}
function select(row:MembershipRecoveryCase){selected.value=row;note.value='';remote.value='';closeUnpaid.value=false}
async function recover() {
  const row=selected.value;if(!row||note.value.trim().length<10)return
  await props.client.recover!({kind:closeUnpaid.value?'UPGRADE_VOID':row.kind,id:row.id,revision:row.revision,
    eventType:row.eventType,fingerprint:row.fingerprint,remoteId:remote.value.trim(),note:note.value.trim()})
  await load(page.value);notice.value='核对记录已保存，后续验款由后台任务执行，不会直接补发积分。'
}
onMounted(()=>operate(()=>load()))
</script>
<template>
  <section class="panel">
    <div class="panel-head"><h2>订阅异常单恢复</h2><button :disabled="busy" @click="operate(()=>load(page))">刷新异常单</button></div>
    <label>异常类型 <select v-model="kind" :disabled="busy" @change="operate(()=>load())"><option value="INBOX">Stripe 回调待人工处理</option><option value="INBOX_PAYPAL">PayPal 回调待人工处理</option><option value="UPGRADE">会员升级卡单</option><option value="PAYPAL">PayPal 创建结果丢失</option></select></label>
    <p>仅恢复处理流程。渠道验款通过后才发放权益；不会重新创建订阅或直接修改余额。</p>
    <p v-if="error" role="alert">{{error}}</p><p v-if="notice" role="status">{{notice}}</p>
    <p v-if="!busy&&!items.length">暂无该类异常单。</p>
    <ul><li v-for="row in items" :key="row.id"><button :disabled="busy" @click="select(row)">{{row.id}} · {{row.state}} · {{new Date(row.createdAt).toLocaleString('zh-CN')}}</button></li></ul>
    <form v-if="selected" @submit.prevent="operate(recover)">
      <p>记录：{{selected.id}} · 版本 {{selected.revision}}</p>
      <label v-if="!kind.startsWith('INBOX')">{{kind==='UPGRADE'?'原始 Stripe 升级账单 ID（in_）':'原始 PayPal 订阅 ID（I-）'}}<input v-model="remote" required maxlength="128" :disabled="busy" /></label>
      <p v-if="!kind.startsWith('INBOX')">请从支付渠道后台核实原始单号。系统还会校验账号归属、套餐和本地关联信息。</p>
      <label v-if="kind==='UPGRADE'"><span><input type="checkbox" v-model="closeUnpaid" :disabled="busy" /> 作废该笔未付升级账单并关闭升级（渠道作废后不可恢复）</span></label>
      <label>核对依据（至少 10 字）<textarea v-model="note" required minlength="10" maxlength="1000" :disabled="busy" /></label>
      <button :disabled="busy||note.trim().length<10||(!kind.startsWith('INBOX')&&!remote.trim())">{{closeUnpaid?'确认作废未付升级单':'提交核对并恢复处理'}}</button>
    </form>
    <div><button :disabled="busy||page===0" @click="operate(()=>load(page-1))">上一页</button><button :disabled="busy||!more" @click="operate(()=>load(page+1))">下一页</button></div>
  </section>
</template>
<style scoped>
.panel { margin-top:24px; } li { margin:10px 0; overflow-wrap:anywhere; } form { display:grid; gap:12px; padding:18px; background:#faf6f2; border-radius:12px; } label { display:grid; gap:8px; } input,textarea,select { border:1px solid #d7ccc4; border-radius:8px; padding:10px; } textarea { min-height:90px; } [role=alert] { color:#a4312a; }
</style>
