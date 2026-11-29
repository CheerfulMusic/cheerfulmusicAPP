<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef, ref } from 'vue'
import { RequestError, serverClient } from './client'
import { distributionTodoLabels, paymentIssueLabels, type DistributionTodoStage, type Employee, type OperationsClient, type PaymentIssue } from './model'
import EditorialView from './EditorialView.vue'
import EmployeeAccessView from './EmployeeAccessView.vue'
import SongLibraryView from './SongLibraryView.vue'
import PaymentView from './PaymentView.vue'
import DistributionView from './DistributionView.vue'
import ChannelView from './ChannelView.vue'
import WorkbenchTodos from './WorkbenchTodos.vue'
import FailedDeliveryView from './FailedDeliveryView.vue'
import SongMetricsView from './SongMetricsView.vue'
import ImageReviewView from './ImageReviewView.vue'

const signInFailed = new URLSearchParams(location.search).get('signIn') === 'failed'
const demo = import.meta.env.DEV && import.meta.env.MODE === 'demo'
const localDirect = import.meta.env.DEV && import.meta.env.MODE === 'development'
const client = shallowRef<OperationsClient>(serverClient())
const employee = ref<Employee>()
const loading = ref(true)
const error = ref('')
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
    { key: 'carousel', name: '广场轮播', icon: '▣' },
    { key: 'playlists', name: '风格歌单', icon: '♫' },
    { key: 'trending', name: '首页热歌', icon: '♬' },
    { key: 'summit', name: '峰会歌单', icon: '♫' },
    { key: 'song-library', name: '歌曲素材库', icon: '♫' },
    { key: 'song-metrics', name: '歌曲数据', icon: '▥' },
    { key: 'image-reviews', name: '图片审核', icon: '▣' },
    { key: 'history', name: '发布记录', icon: '▤' },
  ] },
  { label: '全球发行', links: [
    { key: 'distribution', name: '发行申请', icon: '↗' },
    { key: 'delivery-failures', name: '平台投递失败', icon: '!' },
    { key: 'channels', name: '渠道管理', icon: '◇' },
  ] },
  { label: '财务管理', links: [{ key: 'payments', name: '支付订单', icon: '▭' }] },
  { label: '系统', links: [{ key: 'staff', name: '员工权限', icon: '◎' }] },
]
const links = groups.flatMap(group => group.links)
const active = computed(() => links.find(link => link.key === page.value) ?? links[0]!)
const syncPage = () => { hash.value = location.hash.slice(1) }
const isEditorial = computed(() => !['song-library', 'song-metrics', 'image-reviews'].includes(active.value.key)
  && groups[1]!.links.some(link => link.key === active.value.key))
const canAdjustMetrics = computed(() => !!(client.value.songMetrics && (employee.value?.canAdjustSongMetrics
  ?? (employee.value?.canEdit && employee.value.canPublish))))
const canReviewImages = computed(() => !!(client.value.imageReviews && (employee.value?.canReviewImages
  ?? (employee.value?.canEdit && employee.value.canPublish))))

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
  try { await client.value.logout(); employee.value = undefined; error.value = '' }
  catch (cause) { error.value = cause instanceof Error ? cause.message : '退出失败' }
}
function sessionExpired() { employee.value = undefined; error.value = '会话已过期，请重新登录' }

onMounted(() => { window.addEventListener('hashchange', syncPage); void load() })
onUnmounted(() => window.removeEventListener('hashchange', syncPage))
</script>

<template>
  <main v-if="!employee" class="login">
    <section class="login-card">
      <div class="brand"><span class="wave" aria-hidden="true"><i/><i/><i/><i/><i/></span>Cheerful Music</div>
      <h1>员工登录</h1>
      <p>{{ localDirect ? '使用本机管理员账号进入运营后台。' : '使用公司账号进入运营后台。' }}</p>
      <p v-if="error || signInFailed" class="error" role="alert">{{ error || '登录未完成，请重试。' }}</p>
      <button v-if="loading || demo" class="button primary" :disabled="loading" @click="load">{{ loading ? '正在检查会话…' : '进入本地演示' }}</button>
      <a v-else-if="localDirect" class="button primary" href="/api/admin/auth/local">使用本机账号登录 <span aria-hidden="true">→</span></a>
      <a v-else class="button primary" href="/api/admin/auth/start/operations">使用公司账号登录 <span aria-hidden="true">→</span></a>
    </section>
  </main>
  <div v-else class="shell">
    <aside class="sidebar">
      <a class="brand" href="#workspace"><span class="wave" aria-hidden="true"><i/><i/><i/><i/><i/></span><span>Cheerful Music<small>运营后台</small></span></a>
      <nav aria-label="后台导航">
        <section v-for="group in groups" :key="group.label">
          <p v-if="group.label" class="group-label">{{ group.label }}</p>
          <template v-for="link in group.links" :key="link.key">
            <a v-if="(link.key !== 'payments' || employee.canViewPayments) && (link.key !== 'song-metrics' || canAdjustMetrics)
              && (link.key !== 'song-library' || client.songLibrary)
              && (link.key !== 'channels' || !employee.rbacManaged || employee.canManageChannels)
              && (group.label !== '内容运营' || ['song-metrics', 'image-reviews'].includes(link.key) || employee.canViewContent !== false)
              && (link.key !== 'image-reviews' || canReviewImages) && (!['distribution', 'delivery-failures'].includes(link.key) || employee.canReviewDistribution)" :href="'#' + link.key"
              :aria-current="active.key === link.key ? 'page' : undefined" :class="{ selected: active.key === link.key }">
              <span class="nav-icon" aria-hidden="true">{{ link.icon }}</span>{{ link.name }}
            </a>
          </template>
        </section>
      </nav>
      <div class="employee"><span class="avatar">{{ employee.name.slice(0, 1) }}</span><strong>{{ employee.name }}</strong>
        <button class="plain" @click="logout">退出</button>
      </div>
    </aside>
    <main class="main">
      <div class="trail">运营后台 <span>›</span> {{ active.name }}
        <span v-if="demo" class="demo">本地演示</span>
        <span v-else-if="employee.distributionAcceptance && ['distribution', 'delivery-failures', 'channels'].includes(active.key)"
          class="demo">本地发行验收</span>
      </div>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <EditorialView v-if="isEditorial && employee.canViewContent !== false" :key="active.key" :area="active.key" :title="active.name" :employee="employee" :client="client" @expired="sessionExpired" />
      <SongLibraryView v-else-if="active.key === 'song-library' && client.songLibrary && employee.canViewContent !== false"
        :employee="employee" :client="client" @expired="sessionExpired" />
      <SongMetricsView v-else-if="active.key === 'song-metrics' && canAdjustMetrics" :client="client" @expired="sessionExpired" />
      <ImageReviewView v-else-if="active.key === 'image-reviews' && canReviewImages" :client="client" @expired="sessionExpired" />
      <PaymentView v-else-if="active.key === 'payments' && employee.canViewPayments" :key="hash"
        :client="client" :order-id="focusedOrder" :initial-issue="issue" :can-review="employee.canReviewDistribution"
        :distribution-acceptance="employee.distributionAcceptance" @expired="sessionExpired" />
      <DistributionView v-else-if="active.key === 'distribution' && employee.canReviewDistribution"
        :client="client" :order-id="focusedOrder" :initial-stage="stage" :initial-platform="focusedChannel" :can-view-payments="employee.canViewPayments" @expired="sessionExpired" />
      <FailedDeliveryView v-else-if="active.key === 'delivery-failures' && employee.canReviewDistribution"
        :client="client" @expired="sessionExpired" />
      <ChannelView v-else-if="active.key === 'channels' && (!employee.rbacManaged || employee.canManageChannels)" :client="client" @expired="sessionExpired" />
      <template v-else>
        <header v-if="active.key !== 'staff' || !employee.canManageStaff || !client.access" class="page-head"><h1>{{ active.name }}</h1></header>
        <WorkbenchTodos v-if="active.key === 'workspace'" :client="client" :employee="employee" @expired="sessionExpired" />
        <div v-if="active.key === 'workspace'" class="workbench">
          <section class="panel"><h2>内容运营</h2><div class="work-list">
            <template v-for="link in groups[1]!.links" :key="link.key">
              <a v-if="(link.key !== 'song-metrics' || canAdjustMetrics) && (link.key !== 'image-reviews' || canReviewImages)
                && (link.key !== 'song-library' || client.songLibrary)
                && (['song-metrics', 'image-reviews'].includes(link.key) || employee.canViewContent !== false)"
                :href="'#' + link.key">{{ link.name }} <span>→</span></a>
            </template>
          </div></section>
          <section class="panel"><h2>发行与财务</h2><div class="work-list">
            <a v-if="employee.canReviewDistribution" href="#distribution">全球发行申请 <span>→</span></a><a v-if="!employee.rbacManaged || employee.canManageChannels" href="#channels">发行渠道 <span>→</span></a>
            <a v-if="employee.canViewPayments" href="#payments">支付订单 <span>→</span></a>
          </div></section>
        </div>
        <EmployeeAccessView v-else-if="active.key === 'staff' && employee.canManageStaff && client.access"
          :api="client.access" @expired="sessionExpired" @changed="load" />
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
</template>
