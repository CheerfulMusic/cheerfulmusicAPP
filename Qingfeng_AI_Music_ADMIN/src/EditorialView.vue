<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, toRaw, watch } from 'vue'
import { RequestError } from './client'
import { layoutDiff, layoutHasVisibleItems, move, placementRefKey, placementVersion, refKey, slotLabel, trackSources } from './model'
import { captureEditorialLayout, verifyEditorialPublication } from './editorial-capture'
import CarouselBannerEditor from './CarouselBannerEditor.vue'
import EditorialSongUpload from './EditorialSongUpload.vue'
import EditorialTrackEditor from './EditorialTrackEditor.vue'
import EditorialReleaseReview from './EditorialReleaseReview.vue'
import type { CarouselBanner, EditorialAudience, Employee, FrontPublication, Layout, OperationsClient, Placement, PublicationReview, Ref, Release, Track } from './model'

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
const pickMode = ref<'library' | 'upload'>('library')
const uploading = ref(false)
const query = ref('')
const audio = ref<Track>()
const audioPlayer = ref<HTMLAudioElement>()
const audioError = ref('')
const bannerReference = ref<Ref>()
const trackEditor = ref<{ reference: Ref; track: Track }>()
const mobile = ref(false)
const busy = ref(false)
const searching = ref(false)
const notice = ref('')
const error = ref('')
const searchError = ref('')
const held = ref<number>()
const opening = ref(false)
const publicationReview = ref<PublicationReview>()
const checkingFront = ref<EditorialAudience>()
const frontResults = ref<Partial<Record<EditorialAudience, FrontPublication | string>>>({})
let verification: AbortController | undefined
let captureOperation: AbortController | undefined
let selection = 0
let searchRequest = 0
let publishAttempt: { fingerprint: string; id: string } | undefined

const available = computed(() => placements.value.filter(item => {
  if (props.area === 'summit') return item.key === 'summit.new-york'
  if (['featured', 'carousel', 'vocal'].includes(props.area)) return item.key === 'discover.' + props.area
  if (props.area === 'playlists') return /^discover\.(playlist|genre)\./.test(item.key)
  return props.area === 'trending' ? item.key.startsWith('home.') : true
}))
const current = computed(() => placements.value.find(item => item.key === key.value))
const dirty = computed(() => Boolean(current.value && JSON.stringify(current.value.draft) !== JSON.stringify(draft.value)))
const items = computed(() => draft.value.items.map(item => ({
  reference: item,
  track: known.value[refKey(item)],
})))
const checkedPlacement = computed(() => !!props.client.publicationCheck
  && ['discover.carousel', 'summit.new-york', 'discover.featured', 'discover.vocal', 'discover.genre.jazz-soul',
    'home.trending.mandopop', 'home.trending.electronic', 'home.trending.global-pop', 'home.trending.hip-hop-rnb'].includes(key.value))
const audiences = computed<EditorialAudience[]>(() => ['guest'])
const audienceLabel = (audience: EditorialAudience) => key.value === 'summit.new-york' ? '公开峰会页'
  : '公开前台'
const baseline = computed(() => history.value.find(item => item.version === 0))
const currentRelease = computed(() => history.value.find(item => item.version === current.value?.publishedVersion))
const pendingPresentation = computed(() => currentRelease.value && layoutDiff(currentRelease.value.layout, draft.value).displayChanged.length)
const comparison = computed(() => currentRelease.value ? layoutDiff(currentRelease.value.layout, draft.value) : undefined)
const trackName = (item: Ref, track?: Track) => item.displayTitle ?? track?.title ?? item.id
const displayName = (item: Ref) => trackName(item, known.value[refKey(item)]) + (item.group === 'wide' ? '（横卡）' : '')

function applyTrackEdit(edit: Pick<Ref, 'displayTitle' | 'coverImage'>) {
  const target = trackEditor.value?.reference
  if (target && draft.value.items.includes(target) && props.employee.canEdit && !busy.value) {
    target.displayTitle = edit.displayTitle
    target.coverImage = edit.coverImage
  }
  trackEditor.value = undefined
}

function trackCover(reference: Ref, track?: Track) {
  return (reference.coverImage && props.client.carouselImageUrl(reference.coverImage)) || track?.cover
}
function publishedRef(reference: Ref) {
  return currentRelease.value?.layout.items.find(item => placementRefKey(item) === placementRefKey(reference))
}

async function playTrack(reference: Ref, track?: Track) {
  if (!track?.audio || reference.source === 'EVENT') return
  const selectedTrack = { ...track, title: trackName(reference, track) }
  audio.value = selectedTrack
  audioError.value = ''
  await nextTick()
  const player = pickerOpen.value ? picker.value?.querySelector('audio') : audioPlayer.value
  if (!player || toRaw(audio.value) !== selectedTrack) return
  try {
    if (player.ended) player.currentTime = 0
    await player.play()
  } catch (cause) {
    if (toRaw(audio.value) !== selectedTrack || cause instanceof DOMException && cause.name === 'AbortError') return
    audioError.value = cause instanceof DOMException && cause.name === 'NotAllowedError'
      ? '浏览器阻止了播放，请点击播放器上的播放键。'
      : '音频暂时无法播放，请重试。'
  }
}
function applyBanner(banner: CarouselBanner | null) {
  if (!bannerReference.value || !props.employee.canEdit || busy.value) return
  const item = draft.value.items.find(reference => placementRefKey(reference) === placementRefKey(bannerReference.value!))
  if (item) item.banner = banner
  bannerReference.value = undefined
}
function previewCover(reference: Ref, track?: Track) {
  const banner = reference.banner
  const id = mobile.value ? banner?.mobileImage ?? banner?.desktopImage : banner?.desktopImage
  return (id && props.client.carouselImageUrl(id)) || trackCover(reference, track)
}
const publishable = computed(() => !!current.value && !!currentRelease.value && !dirty.value && props.employee.canPublish
  && !busy.value && !opening.value)
const grouped = computed(() => key.value.startsWith('discover.genre.') && !!baseline.value)
const selected = computed(() => new Set(draft.value.items.map(item => item.source + ':' + item.id)))
const slotFull = computed(() => draft.value.items.length >= (props.area === 'featured' ? 7 : props.area === 'carousel' ? 10 : 64))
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
  opening.value = true
  draft.value = structuredClone(toRaw(row.draft))
  known.value = {}
  history.value = []
  audio.value = undefined
  trackEditor.value = undefined
  try {
    const versions = await props.client.history(row.key)
    const live = versions.find(record => record.version === row.publishedVersion)?.layout
    const [draftTracks, liveTracks] = await Promise.all([
      row.draft.items.length ? props.client.resolve(row.draft.items) : Promise.resolve([]),
      live?.items.length ? props.client.resolve(live.items) : Promise.resolve([]),
    ])
    if (currentSelection !== selection) return
    remember([...draftTracks, ...liveTracks])
    history.value = versions
  } catch (cause) { if (currentSelection === selection) fail(cause) }
  finally { if (currentSelection === selection) opening.value = false }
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
watch(key, () => {
  notice.value = ''
  error.value = ''
  publicationReview.value = undefined
  verification?.abort()
  frontResults.value = {}
  if (current.value) void openPlacement(current.value)
})
onMounted(() => void load())
onBeforeUnmount(() => {
  captureOperation?.abort()
  verification?.abort()
})

async function search() {
  const request = ++searchRequest
  searching.value = true; searchError.value = ''
  try {
    const result = await props.client.search(query.value.trim(), key.value)
    if (request === searchRequest) { candidates.value = result; remember(result) }
  } catch (cause) {
    if (request !== searchRequest) return
    if (cause instanceof RequestError && cause.status === 401) emit('expired')
    else searchError.value = cause instanceof Error ? cause.message : '无法读取曲库'
  } finally { if (request === searchRequest) searching.value = false }
}
function add(track: Track) {
  if (slotFull.value || selected.value.has(track.ref.source + ':' + track.ref.id)) return
  const group = grouped.value ? 'square' : undefined
  const firstWide = draft.value.items.findIndex(item => item.group === 'wide')
  draft.value.items.splice(group === 'square' && firstWide >= 0 ? firstWide : draft.value.items.length, 0, { ...track.ref, group })
}
async function addEventBanner() {
  busy.value = true; error.value = ''
  try {
    const tracks = await props.client.search('new-york-summit', key.value)
    const event = tracks.find(track => track.ref.source === 'EVENT' && track.ref.id === 'new-york-summit')
    if (!event) throw new Error('当前后端尚未提供峰会横幅，请更新后端后重试。')
    remember([event]); add(event)
    notice.value = '峰会横幅已加入当前草稿，保存并正式发布后生效。'
  } catch (cause) { fail(cause) }
  finally { busy.value = false }
}
function openPicker() {
  pickMode.value = 'library'
  audio.value = undefined
  audioError.value = ''
  picker.value?.showModal()
  pickerOpen.value = true
  void search()
}
function useUpload(track: Track) {
  remember([track])
  add(track)
  notice.value = '歌曲已上传并加入当前草稿，请保存草稿。'
  picker.value?.close()
}

function canMoveToGroup(item: Ref, group: 'square' | 'wide') {
  return !draft.value.items.some(other => other !== item && other.source === item.source && other.id === item.id
    && (other.group ?? 'square') === group)
}
function setGroup(item: Ref, group: 'square' | 'wide') {
  if (!canMoveToGroup(item, group)) return
  item.group = group
  const refs = draft.value.items
  draft.value.items = [...refs.filter(ref => ref.group !== 'wide'), ...refs.filter(ref => ref.group === 'wide')]
}
function canSwap(from: number, to: number) {
  const target = draft.value.items[to]
  return !!target && (!grouped.value || (draft.value.items[from]?.group ?? 'square') === (target.group ?? 'square'))
}
function swap(from: number, to: number) {
  if (canSwap(from, to)) draft.value.items = move(draft.value.items, from, to)
  held.value = undefined
}
async function save() {
  if (!current.value || busy.value || !props.employee.canEdit || !dirty.value) return
  busy.value = true; notice.value = ''; error.value = ''
  try {
    const changed = await props.client.save(current.value.key, placementVersion(current.value), draft.value)
    placements.value = placements.value.map(row => row.key === changed.key ? changed : row)
    draft.value = structuredClone(changed.draft)
    notice.value = '草稿已保存'
  } catch (cause) { fail(cause) } finally { busy.value = false }
}
async function importCurrent() {
  const row = current.value
  if (!row || row.publishedVersion || baseline.value || busy.value || opening.value || !props.employee.canEdit) return
  if ((dirty.value || row.revision > 0) && !window.confirm('导入会替换当前草稿，前台继续展示现有版本。确认导入？')) return
  const operation = new AbortController()
  captureOperation = operation
  busy.value = true; notice.value = '正在读取前台现有内容…'; error.value = ''
  try {
    const layout = props.client.captureExample ? props.client.captureExample(row.key)
      : await captureEditorialLayout(row.key, operation.signal)
    if (operation.signal.aborted) return
    await props.client.importBaseline(row.key, row.revision, layout)
    await load()
    notice.value = '已导入草稿并保存接管前快照'
  } catch (cause) {
    if (!operation.signal.aborted) { fail(cause); notice.value = '' }
  } finally {
    captureOperation = undefined
    busy.value = false
  }
}

async function prepareRelease(target?: number) {
  const row = current.value
  if (!row || !publishable.value) return
  if (!checkedPlacement.value || !props.client.publicationCheck) {
    await release(target)
    return
  }
  busy.value = true; notice.value = ''; error.value = ''
  try {
    publicationReview.value = await props.client.publicationCheck(row.key, placementVersion(row), target)
  } catch (cause) { fail(cause) } finally { busy.value = false }
}

async function verifyFront(audience: EditorialAudience) {
  if (!current.value?.publishedVersion || checkingFront.value) return
  const operation = new AbortController()
  const verifyingKey = key.value
  checkingFront.value = audience
  verification = operation
  try {
    const result = await verifyEditorialPublication(verifyingKey, audience, operation.signal)
    if (!operation.signal.aborted) frontResults.value[audience] = result
  } catch (cause) {
    if (!operation.signal.aborted) frontResults.value[audience] = cause instanceof Error ? cause.message : '前台核验失败'
  } finally {
    verification = undefined
    checkingFront.value = undefined
  }
}

function frontStatus(audience: EditorialAudience) {
  const found = frontResults.value[audience]
  if (typeof found === 'string') return found
  if (!found) return '待核验'
  if (found.status === 'invite-required') return '请先在前台通过邀请码验证'
  if (found.status === 'fallback') return '前台仍显示原始内容'
  if (found.status === 'unavailable') return '前台暂时无法读取'
  if (found.status !== 'loaded') return ''
  if (found.version !== current.value?.publishedVersion) return '前台读取 v' + found.version + '，与后台版本不同'
  if (!found.images) return '已读到 v' + found.version + '，前台尚未支持封面核验，请更新前台后重试'
  if (found.images.failed) return '已读到 v' + found.version + '，但 ' + found.images.failed + ' 张封面加载失败，请重试'
  return '已读到 v' + found.version + (found.enabled ? ' · ' + found.count + ' 首曲目 · ' + found.images.checked + ' 张封面已核验' : ' · 已停用')
}

function frontMatches(audience: EditorialAudience) {
  const found = frontResults.value[audience]
  return typeof found === 'object' && found.status === 'loaded' && found.version === current.value?.publishedVersion
    && !!found.images && found.images.failed === 0
}

async function release(target?: number, confirmEmpty?: boolean) {
  const row = current.value
  if (!row || !publishable.value) return
  const label = slotLabel(row.key)
  const prepared = target === undefined ? draft.value : history.value.find(item => item.version === target)?.layout
  if (!prepared) return
  const isEmpty = confirmEmpty ?? !layoutHasVisibleItems(prepared)
  const operation = target === undefined ? '发布当前草稿' : target === 0 ? '恢复接管前内容' : '恢复至 v' + target
  const impact = isEmpty ? '\n操作后前台该栏目在当前时段没有可展示内容。' : ''
  if (confirmEmpty === undefined && !window.confirm('「' + label + '」' + operation + '？' + impact)) return
  busy.value = true; notice.value = ''; error.value = ''
  try {
    const fingerprint = JSON.stringify([row.key, row.revision, row.publishedVersion, target])
    if (publishAttempt?.fingerprint !== fingerprint) publishAttempt = { fingerprint, id: crypto.randomUUID() }
    const version = await props.client.publish(row.key, placementVersion(row), publishAttempt.id, target, isEmpty)
    publishAttempt = undefined
    publicationReview.value = undefined
    verification?.abort()
    frontResults.value = {}
    await load()
    notice.value = target === undefined ? `已发布 v${version.version}` : `已恢复并发布 v${version.version}`
  } catch (cause) { fail(cause) } finally { busy.value = false }
}
</script>

<template>
  <header class="page-head">
    <h1>{{ title }}</h1>
    <div v-if="area !== 'history'" class="actions">
      <span class="quiet">{{ dirty ? '有未保存改动' : current?.publishedVersion ? '已发布 v' + current.publishedVersion : '待发布' }}</span>
      <button v-if="current && !current.publishedVersion && !baseline" class="button"
        :disabled="busy || opening || !employee.canEdit" @click="importCurrent">导入前台现有内容</button>
      <button class="button" :disabled="!dirty || busy || opening || !employee.canEdit" @click="save">保存草稿</button>
      <button class="button primary" :disabled="!publishable || (!checkedPlacement && invalid)" @click="prepareRelease()">{{ checkedPlacement ? '检查并发布' : '发布更新' }}</button>
    </div>
  </header>
  <p v-if="notice" class="notice" role="status">{{ notice }}</p>
  <div v-if="error" class="error" role="alert">{{ error }} <button class="plain" :disabled="busy" @click="load">重新加载</button></div>
  <section v-if="!current" class="panel empty">{{ busy ? '正在读取栏目…' : area === 'summit' ? '峰会歌单尚未初始化，请应用运营位迁移。' : '暂无可管理的栏目。' }}</section>
  <template v-else>
    <div v-if="available.length > 1" class="slot-select">
      <label for="placement">管理栏目</label>
      <select id="placement" :value="key" :disabled="busy" @change="choose(($event.target as HTMLSelectElement).value)">
        <option v-for="row in available" :key="row.key" :value="row.key">{{ slotLabel(row.key) }}</option>
      </select>
    </div>
    <section v-if="checkedPlacement && current.publishedVersion" class="panel summary publication-status">
      <div class="panel-head"><h2>前台生效确认</h2><span class="quiet">后台已发布 v{{ current.publishedVersion }}</span></div>
      <p class="quiet">列表展示当前草稿。{{ pendingPresentation ? pendingPresentation + ' 首歌曲的名称或封面待发布。' : '' }}保存草稿不会改变线上内容，请正式发布后核验前台版本与封面。</p>
      <div v-for="audience in audiences" :key="audience" class="publication-status-row">
        <strong>{{ audienceLabel(audience) }}</strong>
        <span :class="{ 'publication-confirmed': frontMatches(audience) }" role="status">{{ frontStatus(audience) }}</span>
        <button class="button" :disabled="!!checkingFront || busy || opening" @click="verifyFront(audience)">
          {{ checkingFront === audience ? '正在读取…' : '核验前台' }}
        </button>
      </div>
    </section>
    <section v-if="area === 'history'" class="panel">
      <div class="panel-head"><h2>{{ slotLabel(key) }}</h2></div>
      <div class="table-wrap"><table><thead><tr><th>版本</th><th>操作</th><th>曲目数</th><th>时间</th><th>操作人</th><th>状态</th><th>操作</th></tr></thead>
      <tbody><tr v-for="record in history" :key="record.version">
        <td>{{ record.version === 0 ? '接管前快照' : 'v' + record.version }}</td>
        <td>{{ record.version === 0 ? '导入' : record.restoredFrom === 0 ? '恢复接管前内容'
          : record.restoredFrom == null ? '发布' : '恢复 v' + record.restoredFrom }}</td>
        <td>{{ record.layout.items.length }}</td><td>{{ formatDate(record.publishedAt) }}</td>
        <td>{{ record.actor === employee.id ? employee.name : record.actor }}</td>
        <td><span class="tag" :class="record.version !== 0 && record.version === current.publishedVersion ? 'paid' : ''">{{ record.version === 0 ? '原始快照' : record.version === current.publishedVersion ? '已生效' : '历史版本' }}</span></td>
        <td><button class="plain link" :disabled="!publishable || record.version === current.publishedVersion"
          @click="prepareRelease(record.version)">{{ checkedPlacement ? '检查并恢复' : record.version === 0 ? '恢复接管前内容' : '恢复此版本' }}</button></td>
      </tr></tbody></table></div>
      <p v-if="history.length === 0" class="empty">该栏目暂无发布记录。</p>
    </section>
    <section v-if="area !== 'history' && !current.publishedVersion && !baseline" class="panel summary">
      <p class="quiet">首次发布前，请先导入前台现有内容。导入会保存快照，并把现有曲目和顺序放进草稿。</p>
    </section>
    <section v-if="area !== 'history' && comparison" class="panel summary">
      <h2>发布前对比</h2>
      <p class="quiet">对比{{ current.publishedVersion ? '当前发布 v' + current.publishedVersion : '接管前快照' }}{{ !comparison.enabledChanged ? '' : draft.enabled ? ' · 重新启用' : ' · 停用栏目' }}</p>
      <p v-if="!layoutHasVisibleItems(draft)" class="error">发布后前台该栏目在当前时段没有可展示内容。</p>
      <dl>
        <dt>新增 {{ comparison.added.length }}</dt><dd>{{ comparison.added.map(displayName).join('、') || '无' }}</dd>
        <dt>移出 {{ comparison.removed.length }}</dt><dd>{{ comparison.removed.map(displayName).join('、') || '无' }}</dd>
        <dt>顺序变化 {{ comparison.reordered.length }}</dt><dd>{{ comparison.reordered.map(displayName).join('、') || '无' }}</dd>
        <template v-if="comparison.displayChanged.length"><dt>名称或封面变更 {{ comparison.displayChanged.length }}</dt>
          <dd>{{ comparison.displayChanged.map(displayName).join('、') }}</dd></template>
        <template v-if="area === 'carousel'"><dt>横幅设置变更 {{ comparison.bannerChanged.length }}</dt>
          <dd>{{ comparison.bannerChanged.map(displayName).join('、') || '无' }}</dd></template>
      </dl>
    </section>
    <div v-if="area !== 'history'" class="editor-grid">
      <section class="panel song-panel">
        <div class="panel-head"><h2>{{ area === 'carousel' ? '轮播内容' : '推荐曲目' }}</h2>
          <button v-if="area === 'carousel'" class="button" :disabled="busy || opening || !employee.canEdit || slotFull || selected.has('EVENT:new-york-summit')" @click="addEventBanner">＋ 添加峰会横幅</button>
          <button class="button" :disabled="busy || !employee.canEdit || slotFull" @click="openPicker">＋ 添加歌曲</button>
        </div>
        <div class="panel-meta">
          <label><input v-model="draft.enabled" type="checkbox" :disabled="busy || !employee.canEdit"> 启用栏目</label>
          <span v-if="area === 'carousel'" class="quiet">正式发布后，所有访客使用同一份轮播内容。</span>
          <span>{{ area === 'trending' ? '前台按热度排序' : '拖动或使用箭头调整顺序' }}</span>
        </div>
        <div class="table-wrap"><table><thead><tr><th>排序</th><th>歌曲</th><th>来源</th><th>操作</th></tr></thead>
          <tbody><tr v-for="({ track, reference }, index) in items" :key="placementRefKey(reference)"
            :class="{ listening: audio && refKey(audio.ref) === refKey(reference) }" @dragover.prevent
            @drop.prevent="held !== undefined && swap(held, index)">
            <td><span class="order" :draggable="employee.canEdit && !busy" @dragstart="held = index" @dragend="held = undefined">⠿ {{ index + 1 }}</span>
              <button class="icon-button" :disabled="!employee.canEdit || busy || !canSwap(index, index - 1)" aria-label="上移" @click="swap(index, index - 1)">↑</button>
              <button class="icon-button" :disabled="!employee.canEdit || busy || !canSwap(index, index + 1)" aria-label="下移" @click="swap(index, index + 1)">↓</button></td>
            <td><div class="song"><img v-if="trackCover(reference, track)" :src="trackCover(reference, track)" alt="" width="52" height="52"><div>
              <strong>{{ trackName(reference, track) }}</strong><small>{{ track?.artist ?? '曲目已不可用' }}{{ reference.group === 'wide' ? ' · 横卡' : '' }}</small></div></div></td>
            <td>{{ trackSources[reference.source] }}
              <select v-if="grouped" :value="reference.group ?? 'square'" :aria-label="displayName(reference) + '展示分组'" :disabled="busy || !employee.canEdit"
                @change="setGroup(reference, ($event.target as HTMLSelectElement).value as 'square' | 'wide')">
                <option value="square" :disabled="!canMoveToGroup(reference, 'square')">方卡</option>
                <option value="wide" :disabled="!canMoveToGroup(reference, 'wide')">横卡</option>
              </select></td>
            <td><button class="icon-button play" :disabled="!track?.audio || reference.source === 'EVENT'" aria-label="试听" @click="playTrack(reference, track)">▶</button>
              <button v-if="track && employee.canEdit" class="plain link" :disabled="busy || opening"
                :aria-label="'编辑歌曲 ' + trackName(reference, track)" @click="trackEditor = { reference, track }">编辑</button>
              <button v-if="area === 'carousel'" class="plain link" :disabled="busy || !employee.canEdit"
                :aria-label="displayName(reference) + '横幅设置'" @click="bannerReference = reference">横幅设置</button>
              <button class="plain link" :disabled="busy || !employee.canEdit" @click="draft.items.splice(index, 1)">移出</button></td>
          </tr></tbody></table></div>
        <p v-if="items.length === 0" class="empty">当前草稿为空。添加歌曲后可预览展示效果。</p>
        <div v-if="audio && !pickerOpen" class="player">
          <strong>{{ audio.title }}</strong>
          <audio ref="audioPlayer" :key="audio.audio" :src="audio.audio" controls preload="none"
            @playing="audioError = ''" @error="audioError = '音频暂时无法播放，请重试。'" />
          <span v-if="audioError" role="status">{{ audioError }}</span>
          <button class="plain" @click="audio = undefined">关闭</button>
        </div>
      </section>
      <section class="panel preview">
        <div class="panel-head"><h2>前台预览</h2><div class="segments"><button :class="{ on: !mobile }" @click="mobile = false">桌面</button><button :class="{ on: mobile }" @click="mobile = true">手机</button></div></div>
        <div class="preview-body" :class="{ mobile, 'carousel-preview': area === 'carousel' }">
          <h3>{{ slotLabel(key) }}</h3>
          <p v-if="!draft.enabled || !items.some(item => item.track)" class="quiet">{{ draft.enabled ? '暂无可展示曲目' : '栏目已停用' }}</p>
          <div v-else class="preview-tracks">
            <button v-for="{ track, reference } in items.filter(item => item.track)" :key="placementRefKey(reference)" @click="playTrack(reference, track)">
              <img :src="previewCover(reference, track)" alt="" width="200" height="200"><strong>{{ trackName(reference, track) }}</strong><span>{{ reference.source === 'EVENT' ? '活动横幅' : '▶' }}</span>
            </button>
          </div>
        </div>
      </section>
    </div>
  </template>
  <EditorialReleaseReview v-if="publicationReview"
    :review="publicationReview" :carousel="key === 'discover.carousel'" :before="currentRelease?.layout"
    :busy="busy" :error="error" :image-url="client.carouselImageUrl"
    @close="publicationReview = undefined" @confirm="confirmEmpty => release(publicationReview?.targetVersion ?? undefined, confirmEmpty)" />
  <CarouselBannerEditor v-if="bannerReference" :client="client" :reference="bannerReference" :title="displayName(bannerReference)"
    @close="bannerReference = undefined" @apply="applyBanner" @expired="emit('expired')" />
  <EditorialTrackEditor v-if="trackEditor" :client="client" :reference="trackEditor.reference" :track="trackEditor.track" :published="publishedRef(trackEditor.reference)"
    @close="trackEditor = undefined" @apply="applyTrackEdit" @expired="emit('expired')" />
  <dialog ref="picker" class="picker" @close="pickerOpen = false; pickMode = 'library'; audio = undefined"
    @cancel="uploading && $event.preventDefault()">
    <div class="panel-head"><h2>添加歌曲</h2><button class="plain" :disabled="uploading" @click="picker?.close()">关闭</button></div>
    <div v-if="client.uploadSong" class="tools" aria-label="添加歌曲方式">
      <button type="button" class="button" :class="{ primary: pickMode === 'library' }"
        :aria-pressed="pickMode === 'library'" :disabled="uploading" @click="pickMode = 'library'; search()">搜索曲库</button>
      <button type="button" class="button" :class="{ primary: pickMode === 'upload' }"
        :aria-pressed="pickMode === 'upload'" :disabled="slotFull" @click="pickMode = 'upload'; audio = undefined">上传歌曲</button>
    </div>
    <EditorialSongUpload v-if="pickMode === 'upload' && client.uploadSong" :upload="client.uploadSong"
      @uploaded="useUpload" @busy="uploading = $event" @expired="emit('expired')" />
    <template v-else>
    <form class="tools" @submit.prevent="search"><input v-model="query" autofocus placeholder="搜索歌曲名称" aria-label="搜索歌曲名称"><button class="button">搜索</button></form>
    <p v-if="searchError" class="error">{{ searchError }}</p>
    <p v-else-if="candidates.length === 0" class="empty">{{ searching ? '正在搜索…' : '没有找到歌曲。' }}</p>
    <p v-if="audio && audioError" class="error" role="status">{{ audioError }}</p>
    <div class="pick-list"><div v-for="track in candidates" :key="refKey(track.ref)" class="pick-row">
      <div class="song"><img :src="track.cover" alt="" width="46" height="46"><div><strong>{{ track.title }}</strong><small>{{ track.artist }}</small></div></div>
      <audio v-if="audio && refKey(audio.ref) === refKey(track.ref)" :src="track.audio" controls preload="none"
        @playing="audioError = ''" @error="audioError = '音频暂时无法播放，请重试。'" />
      <button v-else class="icon-button play" aria-label="试听" :disabled="track.ref.source === 'EVENT' || !track.audio" @click="playTrack(track.ref, track)">▶</button>
      <button class="button" :disabled="slotFull || selected.has(track.ref.source + ':' + track.ref.id)" @click="add(track)">{{ selected.has(track.ref.source + ':' + track.ref.id) ? '已添加' : '加入' }}</button>
    </div></div>
    <footer><button class="button primary" @click="picker?.close()">完成</button></footer>
    </template>
  </dialog>
</template>
