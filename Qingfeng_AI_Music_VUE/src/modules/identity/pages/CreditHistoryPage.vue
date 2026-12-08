<script setup lang="ts">
import { computed, ref, watch, onMounted, onBeforeUnmount } from 'vue'
import { t, formatDate } from '../../../shared/i18n'
import { accountState } from '../../../shared/identity/account-state'
import { logtoState } from '../../../shared/identity/logto-state'
import { showLoginDialog } from '../../../shared/identity/login-dialog'
import { loadCreditHistory, type CreditHistory } from '../api/credit-history'
import { ensureCreator, currentCreatorId } from '../../../shared/http/api-client'

const scope=ref('CONSUMPTION'),kind=ref('ALL'),state=ref('ALL'),range=ref('30'),page=ref(0),refresh=ref(0)
const data=ref<CreditHistory>(),loading=ref(false),error=ref(''),copied=ref('')
const cursors=ref<string[]>([])
function resetPages(){page.value=0;cursors.value=[]}
function nextPage(){if(data.value?.nextCursor){cursors.value[page.value]=data.value.nextCursor;page.value++}}
const dateValue=(date:Date)=>`${date.getFullYear()}-${String(date.getMonth()+1).padStart(2,'0')}-${String(date.getDate()).padStart(2,'0')}`
const today=new Date(),start=ref(dateValue(new Date(today.getFullYear(),today.getMonth(),today.getDate()-29))),end=ref(dateValue(today))
const signedIn=computed(()=>accountState.value.authenticated||logtoState.value.authenticated)
const identityChanged=()=>{data.value=undefined;resetPages();refresh.value++}
onMounted(()=>window.addEventListener('qingfeng:identity-changed',identityChanged))
onBeforeUnmount(()=>window.removeEventListener('qingfeng:identity-changed',identityChanged))
const identity=computed(()=>JSON.stringify([accountState.value.authenticated,accountState.value.email,logtoState.value.authenticated,logtoState.value.email,logtoState.value.phoneMasked]))
const kinds:Record<string,string>={ALL:'全部类型',MUSIC:'生成音乐',LYRICS:'生成歌词',REWRITE:'歌词与灵感改写',DOWNLOAD:'下载歌曲',COVER:'制作封面',TIMING:'同步歌词',VIDEO:'制作音乐视频',AVATAR:'生成头像',ASSISTANT:'智能助手',OTHER:'历史积分消费',INCOME:'积分入账',ADJUSTMENT:'积分调整',TOPUP:'充值到账',GIFT:'赠送积分',MEMBERSHIP:'会员积分发放',REFUND:'退分入账'}
const states:Record<string,string>={ALL:'全部状态',COMPLETED:'已完成',PROCESSING:'处理中',REFUNDED:'已退回',REFUND_PENDING:'退款处理中',RECORDED:'已记账',SCHEDULED:'待生效',ACTIVE:'已生效',EXPIRED:'已过期',UNAVAILABLE:'暂不可用',ACTION_REQUIRED:'需要处理'}
const availableKinds=computed(()=>Object.entries(kinds).filter(([key])=>
  ['ALL','MUSIC','LYRICS','REWRITE','DOWNLOAD'].includes(key)
  || (scope.value==='ALL'&&['INCOME','ADJUSTMENT','TOPUP','GIFT','MEMBERSHIP','REFUND'].includes(key))))
watch(range,value=>{if(value!=='custom'){const now=new Date();start.value=dateValue(new Date(now.getFullYear(),now.getMonth(),now.getDate()-Number(value)+1));end.value=dateValue(now)}})
watch([scope,kind,state,start,end,identity,refresh],()=>{resetPages();copied.value=''}, {flush:'sync'})
watch(scope,()=>{kind.value='ALL';state.value='ALL'})
watch([identity,scope,kind,state,start,end,page,refresh],async(_,__,onCleanup)=>{
  let active=true;onCleanup(()=>{active=false})
  data.value=undefined;error.value='';loading.value=false
  if(!signedIn.value)return
  const from=new Date(start.value+'T00:00:00'),until=new Date(end.value+'T00:00:00');until.setDate(until.getDate()+1)
  if(!Number.isFinite(from.getTime())||!Number.isFinite(until.getTime())||from>=until||(until.getTime()-from.getTime())/86400000>366){error.value='请选择有效日期，最多查询一年。';return}
  loading.value=true
  try {
    await ensureCreator()
    if(!active)return
    const owner=currentCreatorId()
    const result=await loadCreditHistory({from:from.toISOString(),to:until.toISOString(),scope:scope.value,kind:kind.value,state:state.value,page:page.value,...(page.value>0?{cursor:cursors.value[page.value-1]}:{})})
    if(active&&owner===currentCreatorId())data.value=result
  } catch {if(active)error.value='暂时无法读取积分记录，请稍后重试。'}
  finally{if(active)loading.value=false}
},{immediate:true})
async function copy(id:string){try{await navigator.clipboard.writeText(id);copied.value=id}catch{copied.value='failed'}}
const signed=(amount:number)=>amount>0?'+'+amount.toLocaleString():amount.toLocaleString()
</script>

<template>
  <section class="credit-history" aria-labelledby="credit-history-title">
    <header class="history-heading"><div><p class="history-eyebrow">{{ t('我的账号') }}</p><h1 id="credit-history-title">{{ t('积分消费记录') }}</h1><p>{{ t('每一次创作，积分去向都清楚。') }}</p></div><RouterLink to="/recharge" class="history-topup">{{ t('充值积分') }} ↗</RouterLink></header>
    <div v-if="!signedIn" class="history-empty"><h2>{{ t('登录后查看你的积分记录') }}</h2><button type="button" @click="showLoginDialog()">{{ t('登录/注册') }}</button></div>
    <template v-else>
      <div class="history-stats" :aria-busy="loading">
        <div><span>{{ t('当前积分') }}</span><strong>{{ data?.balance.toLocaleString() ?? '—' }}</strong></div>
        <div><span>{{ t('累计扣除') }}</span><strong>{{ data?.summary.charged.toLocaleString() ?? '—' }}</strong></div>
        <div><span>{{ t('已退回积分') }}</span><strong>{{ data?.summary.returned.toLocaleString() ?? '—' }}</strong></div>
        <div><span>{{ t(scope==='ALL'?'期间净扣分':'实际消耗') }}</span><strong>{{ data?.summary.spent.toLocaleString() ?? '—' }}</strong></div>
      </div>
      <p class="history-hint">{{ t(scope==='ALL'?'全部变动按实际记账时间逐笔展示。期间净扣分为本期扣分减本期退分，可为负数；会员待生效额度不代表可用余额。':'消费记录按扣分时间筛选，已发生的退款合并到原消费。当前可用余额还受积分有效期及使用范围影响。') }}</p>
      <div class="history-toolbar">
        <div class="history-tabs" :aria-label="t('记录范围')"><button type="button" :aria-pressed="scope==='CONSUMPTION'" @click="scope='CONSUMPTION'">{{ t('消费记录') }}</button><button type="button" :aria-pressed="scope==='ALL'" @click="scope='ALL'">{{ t('全部积分变动') }}</button></div>
        <button type="button" class="history-refresh" :disabled="loading" @click="refresh++">{{ t('刷新') }} ↻</button>
      </div>
      <form class="history-filters" @submit.prevent>
        <label>{{ t('时间范围') }}<select v-model="range"><option value="7">{{ t('近7天') }}</option><option value="30">{{ t('近30天') }}</option><option value="custom">{{ t('自定义日期') }}</option></select></label>
        <template v-if="range==='custom'"><label>{{ t('开始日期') }}<input v-model="start" type="date"></label><label>{{ t('结束日期') }}<input v-model="end" type="date"></label></template>
        <label>{{ t('消费类型') }}<select v-model="kind"><option v-for="[value,label] in availableKinds" :key="value" :value="value">{{ t(label) }}</option></select></label>
        <label>{{ t('记录状态') }}<select v-model="state"><option v-for="(label,value) in states" :key="value" :value="value">{{ t(label) }}</option></select></label>
      </form>
      <p v-if="loading" class="history-empty" role="status">{{ t('正在读取积分记录…') }}</p>
      <div v-else-if="error" class="history-empty" role="alert"><p>{{ t(error) }}</p><button type="button" @click="refresh++">{{ t('重试') }}</button></div>
      <template v-else-if="data">
        <p v-if="!data.items.length" class="history-empty">{{ t('这个时间范围内暂无符合条件的记录。') }}</p>
        <ol v-else class="history-records">
          <li v-for="entry in data.items" :key="entry.id"><article>
            <div class="history-record-top"><div><h2>{{ t(kinds[entry.kind] ?? '积分调整') }}</h2><time :datetime="entry.createdAt">{{ formatDate(entry.createdAt) }}</time></div><div class="history-amount" :class="{income:entry.amount>0}">{{ signed(entry.amount) }} <small>{{ t('积分') }}</small></div><span class="history-state" :class="entry.status.toLowerCase()">{{ t(states[entry.status] ?? '已记账') }}</span></div>
            <p v-if="entry.workId" class="history-work"><RouterLink :to="'/works/'+encodeURIComponent(entry.workId)">{{ entry.workTitle || t('我的原创歌曲') }} ↗</RouterLink></p><p v-else-if="entry.workDeleted" class="history-work">{{ t('已删除作品') }}</p>
            <p v-if="entry.returned>0 && entry.charged>0" class="history-refund">{{ t('扣除 {charged} 积分，已退回 {returned} 积分',{charged:entry.charged,returned:entry.returned}) }}</p>
            <p v-if="entry.availableFrom || entry.availableUntil" class="history-work">{{ t('生效区间') }}：{{ entry.availableFrom?formatDate(entry.availableFrom):'—' }} — {{ entry.availableUntil?formatDate(entry.availableUntil):'—' }}</p>
            <details><summary>{{ t('查看详情') }}</summary><dl><div><dt>{{ t('记录编号') }}</dt><dd>{{ entry.id }} <button type="button" @click="copy(entry.id)">{{ t(copied===entry.id?'已复制':'复制') }}</button></dd></div><div><dt>{{ t('记录时间') }}</dt><dd>{{ formatDate(entry.createdAt) }}</dd></div><div v-if="entry.returnedAt"><dt>{{ t('退分时间') }}</dt><dd>{{ formatDate(entry.returnedAt) }}</dd></div><div><dt>{{ t('实际积分变化') }}</dt><dd>{{ signed(entry.amount) }}</dd></div></dl></details>
          </article></li>
        </ol>
        <nav v-if="page>0 || data.nextCursor" class="history-pagination" :aria-label="t('积分记录分页')"><button type="button" :disabled="page===0" @click="page--">{{ t('上一页') }}</button><span>{{ t('第 {page} 页，共 {total} 条',{page:page+1,total:data.total}) }}</span><button type="button" :disabled="!data.nextCursor" @click="nextPage">{{ t('下一页') }}</button></nav>
      </template>
      <p v-if="copied==='failed'" role="status">{{ t('复制失败，请选中记录编号手动复制。') }}</p>
      <p class="history-footnote">{{ t('这里只展示实际积分账本记录；免费操作不会产生扣分记录。历史记录无法确认用途时，显示为历史积分消费。') }}</p>
    </template>
  </section>
</template>

<style scoped>
.credit-history{max-width:1100px;margin:0 auto;padding:48px 24px 96px;color:#292524}.history-heading{display:flex;justify-content:space-between;align-items:center;gap:20px;margin-bottom:30px}.history-eyebrow{color:#bc4a36;font-size:13px;letter-spacing:.08em}.history-heading h1{font-size:clamp(28px,4vw,38px);margin:8px 0 12px;letter-spacing:-.03em}.history-heading p,.history-hint,.history-footnote{color:#867572;line-height:1.7}.history-heading p{margin:0}.history-topup{padding:12px 18px;border:1px solid #f2d6ce;border-radius:24px;white-space:nowrap;color:#c5462d;text-decoration:none}.history-stats{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));background:#fff;border:1px solid #eedfda;border-radius:22px;overflow:hidden}.history-stats>div{padding:24px;display:flex;flex-direction:column;gap:12px;min-width:0}.history-stats>div+div{border-left:1px solid #f2e9e5}.history-stats span{font-size:14px;color:#867572}.history-stats strong{font-size:30px;overflow-wrap:anywhere;font-variant-numeric:tabular-nums}.history-stats>div:first-child strong{color:#f34d34}.history-hint{font-size:12px;margin:12px 0 32px}.history-toolbar{display:flex;justify-content:space-between;align-items:center;gap:12px}.history-tabs{display:flex;gap:4px;background:#f3ece8;padding:4px;border-radius:28px}.credit-history button{cursor:pointer;font:inherit}.history-tabs button{padding:11px 18px;border:0;border-radius:24px;background:transparent;color:#77635e}.history-tabs button[aria-pressed=true]{background:#fff;color:#cb422c;box-shadow:0 2px 8px #6940260a}.history-refresh{background:none;border:0;color:#b8442d;padding:10px}.history-filters{display:flex;flex-wrap:wrap;gap:14px;margin:22px 0}.history-filters label{font-size:12px;color:#887370;display:flex;flex-direction:column;gap:7px}.history-filters select,.history-filters input{background:#fff;border:1px solid #e8d9d3;border-radius:10px;padding:11px 14px;color:#493f3a;font:inherit;font-size:14px;min-width:140px;max-width:100%}.history-records{list-style:none;margin:0;padding:0;border:1px solid #eedfda;border-radius:18px;background:#fff;overflow:hidden}.history-records li+li{border-top:1px solid #f0e5e0}.history-records article{padding:22px 24px}.history-record-top{display:grid;grid-template-columns:minmax(0,1fr) auto 110px;gap:24px;align-items:center}.history-record-top h2{font-size:16px;margin:0 0 7px}.history-record-top time{font-size:12px;color:#917c75}.history-amount{font-size:23px;font-weight:700;white-space:nowrap;font-variant-numeric:tabular-nums}.history-amount small{font-size:12px;font-weight:400;color:#947e77}.history-amount.income{color:#297e64}.history-state{font-size:12px;color:#836e66;justify-self:end;background:#f6f1ed;padding:6px 10px;border-radius:16px}.history-state.refunded{color:#28765e;background:#edf7f1}.history-state.refund_pending{color:#b36b15;background:#fff6e8}.history-work,.history-refund{font-size:13px;margin:12px 0;color:#8a756d}.history-work a{color:#b44d37;text-decoration:none}.history-refund{color:#32745c}.history-records details{font-size:12px;color:#8d746a;margin-top:14px}.history-records summary{cursor:pointer;width:max-content}.history-records dl{background:#fcf9f7;padding:12px;border-radius:10px;margin-bottom:0}.history-records dl>div{display:grid;grid-template-columns:100px minmax(0,1fr);gap:12px;padding:5px}.history-records dd{margin:0;overflow-wrap:anywhere}.history-records dd button{background:none;border:0;color:#bb4831;padding:0 8px}.history-empty{text-align:center;padding:55px 16px;background:#fff;border:1px solid #eedfda;border-radius:18px;color:#8a756d}.history-empty button,.history-pagination button{background:#fff;border:1px solid #e8d2ca;border-radius:22px;padding:10px 20px;color:#bb4831}.history-pagination{display:flex;justify-content:center;align-items:center;gap:18px;margin-top:24px;font-size:13px}.credit-history button:disabled{opacity:.45;cursor:default}.history-footnote{font-size:12px;margin-top:24px}.credit-history :focus-visible{outline:2px solid #ee765a;outline-offset:3px}
@media(max-width:640px){.credit-history{padding:28px 16px 100px}.history-heading{align-items:flex-start}.history-topup{padding:10px 12px;font-size:12px}.history-stats{grid-template-columns:repeat(2,minmax(0,1fr))}.history-stats>div{padding:18px}.history-stats>div:nth-child(3){border-left:0}.history-stats>div:nth-child(n+3){border-top:1px solid #f2e9e5}.history-stats strong{font-size:26px}.history-tabs button{padding:10px 12px;font-size:13px}.history-filters{gap:10px}.history-filters label{flex:1 1 42%;min-width:0}.history-filters select,.history-filters input{min-width:0;width:100%;box-sizing:border-box}.history-records article{padding:18px 16px}.history-record-top{grid-template-columns:minmax(0,1fr) auto;gap:12px}.history-record-top h2{font-size:15px}.history-state{grid-column:1/-1;justify-self:start}.history-amount{font-size:21px}.history-records dl>div{grid-template-columns:1fr;gap:4px}.history-pagination{gap:12px}.history-pagination button{padding:9px 12px}}
</style>
