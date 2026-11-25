<script setup lang="ts">
import { computed, onMounted, ref, toRaw, watch } from 'vue'
import { RequestError } from './client'
import { move, placementVersion, refKey, slotLabel } from './model'
import type { Employee, Layout, OperationsClient, Placement, Ref, Release, Track } from './model'

const props = defineProps<{ area: string; title: string; employee: Employee; client: OperationsClient }>()
const emit = defineEmits<{ expired: [] }>()
const placements = ref<Placement[]>([])
const key = ref('')
const draft = ref<Layout>({ enabled: true, items: [] })
const known = ref<Record<string, Track>>({})
const history = ref<Release[]>([])
const candidates = ref<Track[]>([])
const picker = ref<HTMLDialogElement>()
const pickerOpen = ref(false)
const query = ref('')
const audio = ref<Track>()
const mobile = ref(false)
const busy = ref(false)
const searching = ref(false)
const notice = ref('')
const error = ref('')
const searchError = ref('')
const held = ref<number>()
let selection = 0
let searchRequest = 0
let publishAttempt: { fingerprint: string; id: string } | undefined

const available = computed(() => placements.value.filter(item => {
  if (props.area === 'featured' || props.area === 'carousel') return item.key === 'discover.' + props.area
  if (props.area === 'playlists') return /^discover\.(playlist|genre)\./.test(item.key)
  return props.area === 'trending' ? item.key.startsWith('home.') : true
}))
const current = computed(() => placements.value.find(item => item.key === key.value))
const dirty = computed(() => Boolean(current.value && JSON.stringify(current.value.draft) !== JSON.stringify(draft.value)))
const items = computed(() => draft.value.items.map(item => ({
  reference: item,
  track: known.value[refKey(item)],
})))
const publishable = computed(() => !!current.value && !dirty.value && props.employee.canPublish && !busy.value)
const selected = computed(() => new Set(draft.value.items.map(item => item.source + ':' + item.id)))
const invalid = computed(() => items.value.some(item => !item.track))
const formatDate = (when: string) => new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(when))

function fail(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  else error.value = cause instanceof Error ? cause.message : '操作失败，请重试'
}
function remember(tracks: Track[]) {
  known.value = { ...known.value, ...Object.fromEntries(tracks.map(track => [refKey(track.ref), track])) }
}
function choose(next: string) {
  if (dirty.value && !window.confirm('当前栏目有未保存的修改，切换栏目将丢弃这些修改。继续切换？')) return
  key.value = next
}
async function openPlacement(row: Placement) {
  const currentSelection = ++selection
  draft.value = structuredClone(toRaw(row.draft))
  known.value = {}
  history.value = []
  audio.value = undefined
  try {
    const [tracks, versions] = await Promise.all([
      row.draft.items.length ? props.client.resolve(row.draft.items) : Promise.resolve([]),
      props.client.history(row.key),
    ])
    if (currentSelection !== selection) return
    remember(tracks)
    history.value = versions
  } catch (cause) { if (currentSelection === selection) fail(cause) }
}
async function load() {
  busy.value = true
  error.value = ''
  try {
    placements.value = await props.client.placements()
    const row = available.value.find(item => item.key === key.value) ?? available.value[0]
    if (row) {
      if (key.value === row.key) await openPlacement(row)
      else key.value = row.key
    }
  } catch (cause) { fail(cause) }
  finally { busy.value = false }
}
watch(key, () => { notice.value = ''; error.value = ''; if (current.value) void openPlacement(current.value) })
onMounted(() => void load())

async function search() {
  const request = ++searchRequest
  searching.value = true; searchError.value = ''
  try {
    const result = await props.client.search(query.value.trim())
    if (request === searchRequest) { candidates.value = result; remember(result) }
  } catch (cause) {
    if (request !== searchRequest) return
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else searchError.value = cause instanceof Error ? cause.message : '无法读取曲库'
  } finally { if (request === searchRequest) searching.value = false }
}
function add(track: Track) {
  if (selected.value.has(track.ref.source + ':' + track.ref.id)) return
  draft.value.items = [...draft.value.items, track.ref]
}
function swap(from: number, to: number) {
  draft.value.items = move(draft.value.items, from, to)
  held.value = undefined
}
async function save() {
  if (!current.value || busy.value || !props.employee.canEdit || !dirty.value) return
  busy.value = true; notice.value = ''; error.value = ''
  try {
    const changed = await props.client.save(current.value.key, placementVersion(current.value), draft.value)
    placements.value = placements.value.map(row => row.key === changed.key ? changed : row)
    notice.value = '草稿已保存'
  } catch (cause) { fail(cause) } finally { busy.value = false }
}
async function release(target?: number) {
  const row = current.value
  if (!row || !publishable.value) return
  const label = slotLabel(row.key)
  if (!window.confirm(target ? `将「${label}」恢复至 v${target} 的内容？`
    : `发布「${label}」的${!draft.value.enabled || !draft.value.items.length ? '空配置' : '当前草稿'}？`)) return
  busy.value = true; notice.value = ''; error.value = ''
  try {
    const fingerprint = JSON.stringify([row.key, row.revision, row.publishedVersion, target])
    if (publishAttempt?.fingerprint !== fingerprint) publishAttempt = { fingerprint, id: crypto.randomUUID() }
    const version = await props.client.publish(row.key, placementVersion(row), publishAttempt.id, target)
    publishAttempt = undefined
    await load()
    notice.value = target ? `已恢复并发布 v${version.version}` : `已发布 v${version.version}`
  } catch (cause) { fail(cause) } finally { busy.value = false }
}
</script>

<template>
  <header class="page-head">
    <h1>{{ title }}</h1>
    <div v-if="area !== 'history'" class="actions">
      <span class="quiet">{{ dirty ? '有未保存改动' : current?.publishedVersion ? '已发布 v' + current.publishedVersion : '待发布' }}</span>
      <button class="button" :disabled="!dirty || busy || !employee.canEdit" @click="save">保存草稿</button>
      <button class="button primary" :disabled="!publishable || invalid" @click="release()">发布更新</button>
    </div>
  </header>
  <p v-if="notice" class="notice" role="status">{{ notice }}</p>
  <div v-if="error" class="error" role="alert">{{ error }} <button class="plain" :disabled="busy" @click="load">重新加载</button></div>
  <section v-if="!current" class="panel empty">{{ busy ? '正在读取栏目…' : '暂无可管理的栏目。' }}</section>
  <template v-else>
    <div v-if="available.length > 1" class="slot-select">
      <label for="placement">管理栏目</label>
      <select id="placement" :value="key" :disabled="busy" @change="choose(($event.target as HTMLSelectElement).value)">
        <option v-for="row in available" :key="row.key" :value="row.key">{{ slotLabel(row.key) }}</option>
      </select>
    </div>
    <section v-if="area === 'history'" class="panel">
      <div class="panel-head"><h2>{{ slotLabel(key) }}</h2></div>
      <div class="table-wrap"><table><thead><tr><th>版本</th><th>操作</th><th>曲目数</th><th>发布时间</th><th>状态</th><th>操作</th></tr></thead>
      <tbody><tr v-for="record in history" :key="record.version">
        <td>v{{ record.version }}</td><td>{{ record.restoredFrom ? '恢复 v' + record.restoredFrom : '发布' }}</td>
        <td>{{ record.layout.items.length }}</td><td>{{ formatDate(record.publishedAt) }}</td>
        <td><span class="tag" :class="record.version === current.publishedVersion ? 'paid' : ''">{{ record.version === current.publishedVersion ? '已生效' : '历史版本' }}</span></td>
        <td><button class="plain link" :disabled="!publishable || record.version === current.publishedVersion" @click="release(record.version)">恢复此版本</button></td>
      </tr></tbody></table></div>
      <p v-if="history.length === 0" class="empty">该栏目暂无发布记录。</p>
    </section>
    <div v-else class="editor-grid">
      <section class="panel song-panel">
        <div class="panel-head"><h2>{{ area === 'carousel' ? '轮播曲目' : '推荐曲目' }}</h2>
          <button class="button" :disabled="busy || !employee.canEdit" @click="picker?.showModal(); pickerOpen = true; search()">＋ 添加歌曲</button>
        </div>
        <div class="panel-meta">
          <label><input v-model="draft.enabled" type="checkbox" :disabled="busy || !employee.canEdit"> 启用栏目</label>
          <span>{{ area === 'trending' ? '前台按热度排序' : '拖动或使用箭头调整顺序' }}</span>
        </div>
        <div class="table-wrap"><table><thead><tr><th>排序</th><th>歌曲</th><th>来源</th><th>操作</th></tr></thead>
          <tbody><tr v-for="({ track, reference }, index) in items" :key="refKey(reference)"
            :class="{ listening: audio && refKey(audio.ref) === refKey(reference) }" @dragover.prevent
            @drop.prevent="held !== undefined && swap(held, index)">
            <td><span class="order" :draggable="employee.canEdit && !busy" @dragstart="held = index" @dragend="held = undefined">⠿ {{ index + 1 }}</span>
              <button class="icon-button" :disabled="!employee.canEdit || busy || index === 0" aria-label="上移" @click="swap(index, index - 1)">↑</button>
              <button class="icon-button" :disabled="!employee.canEdit || busy || index === items.length - 1" aria-label="下移" @click="swap(index, index + 1)">↓</button></td>
            <td><div class="song"><img v-if="track?.cover" :src="track.cover" alt="" width="52" height="52"><div>
              <strong>{{ track?.title ?? reference.id }}</strong><small>{{ track?.artist ?? '曲目已不可用' }}</small></div></div></td>
            <td>{{ reference.source === 'SAMPLE' ? '站内样曲' : '公开作品' }}</td>
            <td><button class="icon-button play" :disabled="!track" aria-label="试听" @click="audio = track">▶</button>
              <button class="plain link" :disabled="busy || !employee.canEdit" @click="draft.items.splice(index, 1)">移出</button></td>
          </tr></tbody></table></div>
        <p v-if="items.length === 0" class="empty">当前草稿为空。添加歌曲后可预览展示效果。</p>
        <div v-if="audio && !pickerOpen" class="player"><strong>{{ audio.title }}</strong><audio :key="audio.audio" :src="audio.audio" controls autoplay preload="none" /><button class="plain" @click="audio = undefined">关闭</button></div>
      </section>
      <section class="panel preview">
        <div class="panel-head"><h2>前台预览</h2><div class="segments"><button :class="{ on: !mobile }" @click="mobile = false">桌面</button><button :class="{ on: mobile }" @click="mobile = true">手机</button></div></div>
        <div class="preview-body" :class="{ mobile, 'carousel-preview': area === 'carousel' }">
          <h3>{{ slotLabel(key) }}</h3>
          <p v-if="!draft.enabled || !items.some(item => item.track)" class="quiet">{{ draft.enabled ? '暂无可展示曲目' : '栏目已停用' }}</p>
          <div v-else class="preview-tracks">
            <button v-for="track in items.flatMap(item => item.track ? [item.track] : [])" :key="refKey(track.ref)" @click="audio = track">
              <img :src="track.cover" alt="" width="200" height="200"><strong>{{ track.title }}</strong><span>▶</span>
            </button>
          </div>
        </div>
      </section>
    </div>
  </template>
  <dialog ref="picker" class="picker" @close="pickerOpen = false">
    <div class="panel-head"><h2>添加歌曲</h2><button class="plain" @click="picker?.close()">关闭</button></div>
    <form class="tools" @submit.prevent="search"><input v-model="query" autofocus placeholder="搜索歌曲名称" aria-label="搜索歌曲名称"><button class="button">搜索</button></form>
    <p v-if="searchError" class="error">{{ searchError }}</p>
    <p v-else-if="candidates.length === 0" class="empty">{{ searching ? '正在搜索…' : '没有找到歌曲。' }}</p>
    <div class="pick-list"><div v-for="track in candidates" :key="refKey(track.ref)" class="pick-row">
      <div class="song"><img :src="track.cover" alt="" width="46" height="46"><div><strong>{{ track.title }}</strong><small>{{ track.artist }}</small></div></div>
      <audio v-if="audio && refKey(audio.ref) === refKey(track.ref)" :src="track.audio" autoplay controls preload="none" />
      <button v-else class="icon-button play" aria-label="试听" @click="audio = track">▶</button>
      <button class="button" :disabled="selected.has(track.ref.source + ':' + track.ref.id)" @click="add(track)">{{ selected.has(track.ref.source + ':' + track.ref.id) ? '已添加' : '加入' }}</button>
    </div></div>
    <footer><button class="button primary" @click="picker?.close()">完成</button></footer>
  </dialog>
</template>
