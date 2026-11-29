<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { RequestError } from './client'
import type { AccessClient, AccessEmployee, AccessRole, AccessSnapshot, AuditPage } from './model'

const props = defineProps<{ api: AccessClient }>()
const emit = defineEmits<{ expired: []; changed: [] }>()
const tabs = { employees: '员工', roles: '角色', audit: '授权记录' }
const labels: Record<string, string> = {
  CONTENT_VIEW: '查看运营内容', CONTENT_EDIT: '内容编辑', CONTENT_PUBLISH: '内容发布', PAYMENTS_VIEW: '查看支付',
  DISTRIBUTION_REVIEW: '发行审核', CHANNEL_MANAGE: '渠道管理', REFUND_REVIEW: '财务复核', IMAGE_REVIEW: '图片审核', SONG_METRICS_ADJUST: '调整歌曲公开数据', STAFF_MANAGE: '管理员工权限',
}
const actions: Record<string,string> = {
  BOOTSTRAP: '初始化管理员', CREATE_EMPLOYEE: '新增员工', SAVE_EMPLOYEE: '更新员工授权',
  ENABLE: '启用员工', DISABLE: '停用员工', RESET_PASSWORD: '重置密码', CREATE_ROLE: '创建角色', SAVE_ROLE: '更新角色权限',
}
const blankEmployee = (): AccessEmployee => ({ id: '', name: '', active: true, revision: null, roles: [], direct: [] })
const blankRole = (): AccessRole => ({ id: '', name: '', revision: 0, permissions: [] })
const tab = ref<keyof typeof tabs>('employees')
const data = ref<AccessSnapshot>()
const employee = ref<AccessEmployee>()
const role = ref<AccessRole>()
const issuer = ref('')
const subject = ref('')
const username = ref('')
const password = ref('')
const page = ref(0)
const history = ref<AuditPage>()
const busy = ref(false)
const error = ref('')
const notice = ref('')
const managedRole = computed(() => role.value?.id !== 'administrator')

function roleNames(ids: string[]) {
  return ids.map(id => data.value?.roles.find(role => role.id === id)?.name ?? id).join('、') || '无'
}

function summary(snapshot: string | null) {
  if (!snapshot) return '无'
  const entry = JSON.parse(snapshot) as AccessEmployee | AccessRole
  if ('roles' in entry) return [entry.name, entry.active ? '已启用' : '已停用',
    '角色 ' + roleNames(entry.roles), '个人授权 ' + (entry.direct.map(code => labels[code]).join('、') || '无')].join(' · ')
  return entry.name + ' · ' + (entry.permissions.map(code => labels[code]).join('、') || '无权限')
}

async function run(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try { await task() }
  catch (cause) {
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else error.value = cause instanceof Error ? cause.message : '操作失败'
  } finally { busy.value = false }
}
async function changeTab(value: keyof typeof tabs) {
  await run(async () => {
    if (value === 'audit') { history.value = await props.api.audit(0); page.value = 0 }
    tab.value = value
  })
}
function openEmployee(value?: AccessEmployee) {
  employee.value = value ? { ...value, roles: [...value.roles], direct: [...value.direct] } : blankEmployee()
  issuer.value = ''; subject.value = ''; username.value = ''; password.value = ''; error.value = ''; notice.value = ''
}
function openRole(value?: AccessRole) {
  role.value = value ? { ...value, permissions: [...value.permissions] } : blankRole()
  error.value = ''; notice.value = ''
}
function saveEmployee() {
  const value = employee.value
  if (!value?.name.trim()) return
  void run(async () => {
    const login = data.value?.passwordAccountsEnabled
      ? { username: username.value, password: value.id ? '' : password.value }
      : { issuer: issuer.value, subject: subject.value }
    const saved = await props.api.saveEmployee(value, login, value.id ? password.value || undefined : undefined)
    openEmployee(saved)
    emit('changed')
    data.value = await props.api.list()
    notice.value = '员工与授权已保存'
  })
}
function saveRole() {
  const value = role.value
  if (!value?.name.trim()) return
  void run(async () => {
    const saved = await props.api.saveRole(value)
    openRole(saved)
    emit('changed')
    data.value = await props.api.list()
    notice.value = '角色已保存'
  })
}
function auditPage(next: number) {
  void run(async () => { history.value = await props.api.audit(next); page.value = next })
}
onMounted(() => void run(async () => { data.value = await props.api.list() }))
</script>

<template>
  <header class="page-head"><h1>员工权限</h1></header>
  <div class="access-tabs segments" aria-label="员工权限管理">
    <button v-for="(label, value) in tabs" :key="value" :class="{ on: tab === value }" :aria-pressed="tab === value"
      :disabled="busy" @click="changeTab(value)">{{ label }}</button>
  </div>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <p v-if="notice" class="notice" role="status">{{ notice }}</p>
  <div v-if="tab === 'employees' && data" class="editor-grid access-grid">
    <section class="panel">
      <div class="panel-head"><h2>员工</h2><button class="button primary" :disabled="busy" @click="openEmployee()">新增员工</button></div>
      <div class="table-wrap"><table><thead><tr><th>员工</th><th>状态</th><th>角色</th><th>操作</th></tr></thead>
        <tbody><tr v-for="item in data.employees" :key="item.id">
          <td>{{ item.name }}<small v-if="item.username" class="staff-username">{{ item.username }}</small></td><td>{{ item.active ? '已启用' : '已停用' }}</td><td>{{ roleNames(item.roles) }}</td>
          <td><button class="plain link" :disabled="busy" @click="openEmployee(item)">编辑</button></td>
        </tr></tbody></table></div>
    </section>
    <form v-if="employee" class="panel access-form" @submit.prevent="saveEmployee">
      <h2>{{ employee.id ? '编辑员工' : '新增员工' }}</h2>
      <label class="field">员工姓名<input v-model="employee.name" required maxlength="100" :disabled="busy"></label>
      <template v-if="!employee.id && data.passwordAccountsEnabled">
        <label class="field">登录账号<input v-model.trim="username" required minlength="3" maxlength="100" autocomplete="off" :disabled="busy"></label>
        <label class="field">初始密码<input v-model="password" type="password" autocomplete="new-password" required minlength="12" maxlength="72" :disabled="busy"></label>
      </template>
      <template v-else-if="!employee.id">
        <label class="field">公司身份提供方 Issuer<input v-model="issuer" required maxlength="500" :disabled="busy"></label>
        <label class="field">员工身份标识 Subject<input v-model="subject" required maxlength="255" :disabled="busy"></label>
      </template>
      <template v-else>
        <label><input v-model="employee.active" type="checkbox" :disabled="busy"> 启用员工</label>
        <label v-if="employee.username" class="field">新密码
          <input v-model="password" type="password" autocomplete="new-password" minlength="12" maxlength="72" placeholder="留空则保留当前密码" :disabled="busy">
        </label>
      </template>
      <fieldset :disabled="busy"><legend>角色</legend>
        <label v-for="item in data.roles" :key="item.id"><input v-model="employee.roles" type="checkbox" :value="item.id"> {{ item.name }}</label>
      </fieldset>
      <fieldset :disabled="busy"><legend>个人授权</legend>
        <label v-for="code in data.permissions" :key="code"><input v-model="employee.direct" type="checkbox" :value="code"> {{ labels[code] }}</label>
      </fieldset>
      <div class="actions"><button type="button" class="button" :disabled="busy" @click="employee = undefined">关闭</button>
        <button class="button primary" :disabled="busy">保存员工</button></div>
    </form>
  </div>
  <div v-if="tab === 'roles' && data" class="editor-grid access-grid">
    <section class="panel">
      <div class="panel-head"><h2>角色</h2><button class="button primary" :disabled="busy" @click="openRole()">新增角色</button></div>
      <div class="table-wrap"><table><thead><tr><th>角色</th><th>权限</th><th>操作</th></tr></thead>
        <tbody><tr v-for="item in data.roles" :key="item.id">
          <td>{{ item.name }}</td><td>{{ item.permissions.map(code => labels[code]).join('、') || '无' }}</td>
          <td><button class="plain link" :disabled="busy" @click="openRole(item)">{{ item.id === 'administrator' ? '查看' : '编辑' }}</button></td>
        </tr></tbody></table></div>
    </section>
    <form v-if="role" class="panel access-form" @submit.prevent="saveRole">
      <h2>{{ role.id ? '角色详情' : '新增角色' }}</h2>
      <label class="field">角色名称<input v-model="role.name" required maxlength="100" :disabled="busy || !managedRole"></label>
      <fieldset :disabled="busy || !managedRole"><legend>角色权限</legend>
        <label v-for="code in data.permissions" :key="code"><input v-model="role.permissions" type="checkbox" :value="code"> {{ labels[code] }}</label>
      </fieldset>
      <div class="actions"><button type="button" class="button" :disabled="busy" @click="role = undefined">关闭</button>
        <button v-if="managedRole" class="button primary" :disabled="busy">保存角色</button></div>
    </form>
  </div>
  <section v-if="tab === 'audit'" class="panel">
    <div class="table-wrap"><table><thead><tr><th>时间</th><th>操作人</th><th>操作</th><th>操作前</th><th>操作后</th></tr></thead>
      <tbody><tr v-for="item in history?.items" :key="item.id">
        <td>{{ new Date(item.at).toLocaleString('zh-CN') }}</td><td>{{ item.actorName }}</td><td>{{ actions[item.action] ?? item.action }}</td>
        <td>{{ summary(item.before) }}</td><td>{{ summary(item.after) }}</td>
      </tr></tbody></table></div>
    <p v-if="!history?.items.length" class="empty">暂无授权记录</p>
    <div v-if="page || history?.hasMore" class="actions audit-pages">
      <button class="button" :disabled="busy || !page" @click="auditPage(page - 1)">上一页</button>
      <button class="button" :disabled="busy || !history?.hasMore" @click="auditPage(page + 1)">下一页</button>
    </div>
  </section>
</template>

<style scoped>
.access-tabs { inline-size: fit-content; margin-bottom: 16px; }
.access-grid { align-items: start; }
.staff-username { display: block; color: var(--muted); }
.access-form { padding: 16px; display: grid; gap: 14px; }
.access-form fieldset { display: flex; flex-wrap: wrap; gap: 8px 14px; margin: 0; border: 1px solid var(--line); }
.audit-pages { padding: 12px; justify-content: flex-end; }
</style>
