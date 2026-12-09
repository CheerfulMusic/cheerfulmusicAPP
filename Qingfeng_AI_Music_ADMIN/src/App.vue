<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef, ref } from 'vue'
import { RequestError, serverClient } from './client'
import { distributionTodoLabels, paymentIssueLabels, type DistributionTodoStage, type Employee, type OperationsClient, type PaymentIssue } from './model'
import EditorialView from './EditorialView.vue'
import EmployeeAccessView from './EmployeeAccessView.vue'
import SongLibraryView from './SongLibraryView.vue'
import SongManagementView from './SongManagementView.vue'
import PaymentView from './PaymentView.vue'
import DistributionView from './DistributionView.vue'
import ChannelView from './ChannelView.vue'
import WorkbenchTodos from './WorkbenchTodos.vue'
import FailedDeliveryView from './FailedDeliveryView.vue'
import SongMetricsView from './SongMetricsView.vue'
import ChannelMonitoringView from './ChannelMonitoringView.vue'
import ImageReviewView from './ImageReviewView.vue'
import TextReviewView from './TextReviewView.vue'
import SummitRewardView from './SummitRewardView.vue'
import UserEntitlementView from './UserEntitlementView.vue'
import SessionExpiredDialog from './SessionExpiredDialog.vue'
import { sessionExpiredEvent, watchSessionActivity } from './session-activity'

const localMonitorAvailable = ['127.0.0.1', 'localhost', '[::1]'].includes(location.hostname)
const signInFailed = new URLSearchParams(location.search).get('signIn') === 'failed'
const demo = import.meta.env.DEV && import.meta.env.MODE === 'demo'
const client = shallowRef<OperationsClient>(serverClient())
const employee = ref<Employee>()
const loading = ref(true)
const error = ref('')
const expired = ref(false)
const resumeError = ref('')
const resuming = ref(false)
let stopActivity: (() => void) | undefined
const hash = ref(location.hash.slice(1))
const page = computed(() => hash.value.split('?', 1)[0] || 'workspace')
const query = computed(() => {
  const start = hash.value.indexOf('?')
  return new URLSearchParams(start < 0 ? '' : hash.value.slice(start + 1))
})
const focusedOrder = computed(() => {
  const id = query.value.get('order')
  return id && /^[A-Za-z0-9-]{1,64}$/.test(id) ? id : undefined
})
const focusedChannel = computed(() => {
  const channel = query.value.get('channel')
  return channel && /^[a-z0-9-]{1,32}$/.test(channel) ? channel : undefined
})
const stage = computed(() => {
  const name = query.value.get('stage')
  return name && Object.hasOwn(distributionTodoLabels, name) ? name as DistributionTodoStage : ''
})
const issue = computed(() => {
  const name = query.value.get('issue')
  return name && Object.hasOwn(paymentIssueLabels, name) ? name as PaymentIssue : ''
})
const groups = [
  { label: '', links: [{ key: 'workspace', name: '工作台', icon: '⌂' }] },
  { label: '内容运营', links: [
    { key: 'featured', name: '青风推荐', icon: '☆' },
    { key: 'vocal', name: '真人演唱', icon: '♫' },
    { key: 'carousel', name: '广场轮播', icon: '▣' },
    { key: 'playlists', name: '风格歌单', icon: '♫' },
    { key: 'trending', name: '首页热歌', icon: '♬' },
    { key: 'summit', name: '峰会歌单', icon: '♫' },
    { key: 'summit-rewards', name: '峰会礼品核销', icon: '✓' },
    { key: 'song-management', name: '歌曲管理', icon: '♫' },
    { key: 'song-library', name: '歌曲素材库', icon: '♫' },
    { key: 'song-metrics', name: '歌曲数据', icon: '▥' },
    { key: 'image-reviews', name: '图片审核', icon: '▣' },
    { key: 'text-reviews', name: '文字审核', icon: '文' },
    { key: 'history', name: '发布记录', icon: '▤' },
  ] },
  { label: '全球发行', links: [
    { key: 'distribution', name: '发行申请', icon: '↗' },
    { key: 'delivery-failures', name: '平台投递失败', icon: '!' },
    { key: 'channels', name: '渠道管理', icon: '◇' },
  ] },
  { label: '财务管理', links: [{ key: 'payments', name: '支付订单', icon: '▭' }] },
  { label: '用户权益', links: [
    { key: 'user-credits', name: '积分管理', icon: '＋' },
    { key: 'user-memberships', name: '会员管理', icon: '♧' },
  ] },
  { label: '系统', links: [
    { key: 'channel-monitoring', name: '外部渠道监控', icon: '▥' },
    { key: 'staff', name: '员工管理', icon: '◎' },
    { key: 'roles', name: '角色管理', icon: '◇' },
    { key: 'access-audit', name: '授权记录', icon: '▤' },
  ] },
]
const links = groups.flatMap(group => group.links)
const active = computed(() => links.find(link => link.key === page.value) ?? links[0]!)
const syncPage = () => { hash.value = location.hash.slice(1) }
const accessSections = new Map<string, 'employees' | 'roles' | 'audit'>([
  ['staff', 'employees'], ['roles', 'roles'], ['access-audit', 'audit'],
])
const accessSection = computed(() => accessSections.get(active.value.key))
const canManageAccess = computed(() => !!(employee.value?.canManageStaff && client.value.access))
const pageTitle = computed(() => active.value.key === 'staff' && !canManageAccess.value ? '我的权限' : active.value.name)
const isEditorial = computed(() => !['song-management', 'song-library', 'song-metrics', 'image-reviews', 'text-reviews', 'summit-rewards'].includes(active.value.key)
  && groups[1]!.links.some(link => link.key === active.value.key))
const canAdjustMetrics = computed(() => !!(client.value.songMetrics && (employee.value?.canAdjustSongMetrics
  ?? (employee.value?.canEdit && employee.value.canPublish))))
const canReviewImages = computed(() => !!(client.value.imageReviews && (employee.value?.canReviewImages
  ?? (employee.value?.canEdit && employee.value.canPublish))))

const canReviewTexts = computed(() => canReviewImages.value && !!client.value.textReviews)

async function load() {
  loading.value = true
  error.value = ''
  try {
    if (demo) client.value = (await import('./demo')).demoClient()
    employee.value = await client.value.session()
  } catch (cause) {
    employee.value = undefined
    if (!(cause instanceof RequestError && cause.status === 401)) error.value = cause instanceof Error ? cause.message : '无法获取员工会话'
  } finally { loading.value = false }
}
async function logout() {
  try { await client.value.logout(); employee.value = undefined; expired.value = false; error.value = '' }
  catch (cause) { error.value = cause instanceof Error ? cause.message : '退出失败' }
}
function sessionExpired() {
  if (employee.value) expired.value = true
  else error.value = '会话已过期，请重新登录'
}

async function checkSession(active: boolean) {
  let current: Employee
  try {
    current = active && client.value.renewSession ? await client.value.renewSession() : await client.value.session()
  } catch (cause) {
    if (!active || !client.value.renewSession || !(cause instanceof RequestError) || cause.status !== 403) throw cause
    // An expired cookie or a login in another tab can invalidate the old CSRF token.
    // Check identity and refresh CSRF first; only this harmless heartbeat may be retried.
    await checkSession(false)
    current = await client.value.renewSession()
  }
  if (employee.value && current.id !== employee.value.id) {
    sessionExpired()
    throw new Error('请使用原账号重新登录，以免将编辑内容提交到其他账号。')
  }
  return current
}

async function resumeSession() {
  resuming.value = true
  resumeError.value = ''
  try {
    employee.value = await checkSession(false)
    expired.value = false
    error.value = ''
  } catch (cause) { resumeError.value = cause instanceof Error ? cause.message : '尚未恢复登录，请重试' }
  finally { resuming.value = false }
}

onMounted(() => {
  window.addEventListener('hashchange', syncPage)
  window.addEventListener(sessionExpiredEvent, sessionExpired)
  if (!demo) stopActivity = watchSessionActivity({
    enabled: () => !!employee.value && !expired.value,
    renew: () => checkSession(true), check: () => checkSession(false), expired: sessionExpired,
  })
  void load()
})
onUnmounted(() => {
  window.removeEventListener('hashchange', syncPage)
  window.removeEventListener(sessionExpiredEvent, sessionExpired)
  stopActivity?.()
})
</script>

<template>
  <main v-if="!employee" class="login">
    <section class="login-card">
      <div class="brand"><span class="wave" aria-hidden="true"><i/><i/><i/><i/><i/></span>Cheerful Music</div>
      <h1>员工登录</h1>
      <p>使用员工账号进入运营后台。</p>
      <p v-if="error || signInFailed" class="error" role="alert">{{ error || '登录未完成，请重试。' }}</p>
      <button v-if="loading || demo" class="button primary" :disabled="loading" @click="load">{{ loading ? '正在检查会话…' : '进入本地演示' }}</button>
      <a v-else class="button primary" href="/api/admin/auth/entry">使用员工账号登录 <span aria-hidden="true">→</span></a>
    </section>
  </main>
  <div v-else class="shell" :inert="expired">
    <aside class="sidebar">
      <a class="brand" href="#workspace"><span class="wave" aria-hidden="true"><i/><i/><i/><i/><i/></span><span>Cheerful Music<small>运营后台</small></span></a>
      <nav aria-label="后台导航">
        <section v-for="group in groups" :key="group.label" v-show="group.label !== '用户权益' || employee.canViewUserEntitlements">
          <p v-if="group.label" class="group-label">{{ group.label }}</p>
          <a v-if="group.label === '系统' && localMonitorAvailable && employee.canManageStaff && !demo"
            href="http://127.0.0.1:15177/system-monitor"><span class="nav-icon" aria-hidden="true">▥</span>实时系统监控</a>
          <template v-for="link in group.links" :key="link.key">
            <a v-if="(link.key !== 'payments' || employee.canViewPayments) && (link.key !== 'song-metrics' || canAdjustMetrics)
              && (link.key !== 'summit-rewards' || employee.canRedeemSummitRewards)
              && (!['user-credits', 'user-memberships'].includes(link.key) || employee.canViewUserEntitlements)
              && (link.key !== 'song-library' || client.songLibrary)
              && (link.key !== 'song-management' || employee.canViewSongs && client.songManagement)
              && (!['roles', 'access-audit'].includes(link.key) || canManageAccess)
              && (link.key !== 'channel-monitoring' || (employee.canManageStaff && client.channelMonitoring))
              && (link.key !== 'channels' || !employee.rbacManaged || employee.canManageChannels)
              && (group.label !== '内容运营' || ['song-metrics', 'image-reviews', 'text-reviews', 'summit-rewards'].includes(link.key) || employee.canViewContent !== false)
              && (link.key !== 'image-reviews' || canReviewImages) && (link.key !== 'text-reviews' || canReviewTexts) && (!['distribution', 'delivery-failures'].includes(link.key) || employee.canReviewDistribution)" :href="'#' + link.key"
              :aria-current="active.key === link.key ? 'page' : undefined" :class="{ selected: active.key === link.key }">
              <span class="nav-icon" aria-hidden="true">{{ link.icon }}</span>{{ link.key === 'staff' && !canManageAccess ? '我的权限' : link.name }}
            </a>
          </template>
        </section>
      </nav>
      <div class="employee"><span class="avatar">{{ employee.name.slice(0, 1) }}</span><strong>{{ employee.name }}</strong>
        <button class="plain" @click="logout">退出</button>
      </div>
    </aside>
    <main class="main">
      <div class="trail">运营后台 <span>›</span> {{ pageTitle }}
        <span v-if="demo" class="demo">本地演示</span>
        <span v-else-if="employee.distributionAcceptance && ['distribution', 'delivery-failures', 'channels'].includes(active.key)"
          class="demo">本地发行验收</span>
      </div>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <SummitRewardView v-if="active.key === 'summit-rewards' && employee.canRedeemSummitRewards && client.summitRewards"
        :api="client.summitRewards" @expired="sessionExpired" />
      <EditorialView v-else-if="isEditorial && employee.canViewContent !== false" :key="active.key" :area="active.key" :title="active.name" :employee="employee" :client="client" @expired="sessionExpired" />
      <SongManagementView v-else-if="active.key === 'song-management' && client.songManagement && employee.canViewSongs" :api="client.songManagement" @expired="sessionExpired" />
      <SongLibraryView v-else-if="active.key === 'song-library' && client.songLibrary && employee.canViewContent !== false"
        :employee="employee" :client="client" :initial-song-id="query.get('song') ?? undefined" @expired="sessionExpired" />
      <SongMetricsView v-else-if="active.key === 'song-metrics' && canAdjustMetrics" :client="client" @expired="sessionExpired" />
      <ChannelMonitoringView v-else-if="active.key === 'channel-monitoring' && employee.canManageStaff && client.channelMonitoring"
        :read="client.channelMonitoring" @expired="sessionExpired" />
      <ImageReviewView v-else-if="active.key === 'image-reviews' && canReviewImages" :client="client" @expired="sessionExpired" />
      <TextReviewView v-else-if="active.key === 'text-reviews' && canReviewTexts" :client="client" @expired="sessionExpired" />
      <UserEntitlementView v-else-if="['user-credits', 'user-memberships'].includes(active.key) && employee.canViewUserEntitlements && client.userEntitlements"
        :key="active.key" :api="client.userEntitlements" :employee="employee" :mode="active.key === 'user-credits' ? 'CREDITS' : 'MEMBERSHIP'" @expired="sessionExpired" />
      <PaymentView v-else-if="active.key === 'payments' && employee.canViewPayments" :key="hash"
        :client="client" :order-id="focusedOrder" :initial-issue="issue" :can-review="employee.canReviewDistribution"
        :distribution-acceptance="employee.distributionAcceptance" @expired="sessionExpired" />
      <DistributionView v-else-if="active.key === 'distribution' && employee.canReviewDistribution"
        :client="client" :order-id="focusedOrder" :initial-stage="stage" :initial-platform="focusedChannel" :can-view-payments="employee.canViewPayments" @expired="sessionExpired" />
      <FailedDeliveryView v-else-if="active.key === 'delivery-failures' && employee.canReviewDistribution"
        :client="client" @expired="sessionExpired" />
      <ChannelView v-else-if="active.key === 'channels' && (!employee.rbacManaged || employee.canManageChannels)" :client="client" @expired="sessionExpired" />
      <EmployeeAccessView v-else-if="accessSection && canManageAccess && client.access" :key="active.key"
        :api="client.access" :section="accessSection" :title="pageTitle" @expired="sessionExpired" @changed="load" />
      <template v-else>
        <header class="page-head"><h1>{{ pageTitle }}</h1></header>
        <WorkbenchTodos v-if="active.key === 'workspace'" :client="client" :employee="employee" @expired="sessionExpired" />
        <div v-if="active.key === 'workspace'" class="workbench">
          <section class="panel"><h2>内容运营</h2><div class="work-list">
            <template v-for="link in groups[1]!.links" :key="link.key">
              <a v-if="(link.key !== 'song-metrics' || canAdjustMetrics) && (link.key !== 'image-reviews' || canReviewImages) && (link.key !== 'text-reviews' || canReviewTexts)
                && (link.key !== 'song-library' || client.songLibrary)
                && (link.key !== 'song-management' || employee.canViewSongs && client.songManagement)
                && (['song-metrics', 'image-reviews', 'text-reviews'].includes(link.key) || employee.canViewContent !== false)"
                :href="'#' + link.key">{{ link.name }} <span>→</span></a>
            </template>
          </div></section>
          <section class="panel"><h2>发行与财务</h2><div class="work-list">
            <a v-if="employee.canReviewDistribution" href="#distribution">全球发行申请 <span>→</span></a><a v-if="!employee.rbacManaged || employee.canManageChannels" href="#channels">发行渠道 <span>→</span></a>
            <a v-if="employee.canViewPayments" href="#payments">支付订单 <span>→</span></a>
          </div></section>
        </div>
        <section v-else-if="active.key === 'staff'" class="panel summary">
          <h2>{{ employee.name }}</h2><dl><dt>内容编辑</dt><dd>{{ employee.canEdit ? '已授权' : '未授权' }}</dd>
          <dt>内容发布</dt><dd>{{ employee.canPublish ? '已授权' : '未授权' }}</dd>
          <dt>支付查看</dt><dd>{{ employee.canViewPayments ? '已授权' : '未授权' }}</dd>
          <dt>发行审核</dt><dd>{{ employee.canReviewDistribution ? '已授权' : '未授权' }}</dd></dl>
        </section>
        <section v-else class="panel empty">
          <h2>当前账号无权查看此页面</h2>
        </section>
      </template>
    </main>
  </div>
  <SessionExpiredDialog v-if="expired" :loading="resuming" :error="resumeError" @resume="resumeSession" />
</template>
