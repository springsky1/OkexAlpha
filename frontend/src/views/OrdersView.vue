<script setup lang="ts">
/* 我的订单（合并页）：把原「订单中心」的六个镜像 tab 并入本页，并在最前面新增「运行中的订单」。

   运行中的订单：两类运行项混排（永续合约实时持仓 / 官方永续合约马丁机器人），影子策略不在本页，
   顶部可按类筛选，点选一行在下方画该项的收益曲线（曲线来自 okx_running_equity 采样表）。
   订单中心六个 tab：前 4 个读本地镜像库（okx_exchange_order / position / fill），
   进入镜像 tab 首次自动同步一轮，「刷新」再同步一次；借币与资金账单直连既有接口。
   4 个镜像 tab 支持勾选多行，汇总笔数 / 盈亏 / 手续费 / 资金费 / 净收益 / 胜率。 */
import { computed, onMounted, reactive, ref } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { fmtTime } from '../lib/format'
import DataTable from '../components/DataTable.vue'
import StateBlock from '../components/StateBlock.vue'
import { useUiStore } from '../stores/ui'
import {
  ACC_NA,
  ORDER_EX_COLS,
  accInt,
  accPnl,
  accIssueText,
  accNoticeText,
  type KvPair,
  type Row
} from './account/acc'
import {
  OC_BILLS_COLS,
  OC_BORROW_COLS,
  OC_EMPTY,
  OC_FILLS_COLS,
  OC_LIMIT,
  OC_POSITION_COLS,
  OC_TABS,
  isMirrorTab,
  ocErrorText,
  ocMetaText,
  ocRowKey,
  ocSelectionPairs,
  ocSelectionSummary,
  type OcTabName
} from './order-center/oc'
import RunningTable from './orders/RunningTable.vue'
import RunningEquityChart from './orders/RunningEquityChart.vue'
import {
  focusOf,
  runningErrorText,
  runningMetaText,
  type RunningEquityPayload,
  type RunningEquityPoint,
  type RunningFocus,
  type RunningIssue,
  type RunningItem,
  type RunningPayload,
  type RunningSyncPayload
} from './orders/running'

/* 运行中列表一次拉取的条数上限（后端默认 100、上限 200） */
const RUNNING_LIMIT = 100
/* 收益曲线一次拉取的采样点上限（后端默认 500、上限 2000） */
const EQUITY_LIMIT = 500

type OrdersTabName = 'running' | OcTabName

/* tab 顺序：运行中的订单在最前，其余沿用原订单中心的六个 tab */
interface OrdersTab {
  name: OrdersTabName
  label: string
  title: string
  desc: string
  hint: string
}

const RUNNING_TAB: OrdersTab = {
  name: 'running',
  label: '运行中',
  title: '运行中的订单',
  desc: '两类运行项：永续合约实时持仓、官方永续合约马丁机器人；影子策略只记账不下真单，收益在「影子交易」页看。点选一行看下方收益曲线。',
  hint: 'GET /api/v1/account/running?kind=all&limit=100 → GET /api/v1/account/running/equity?kind=&key=&limit=500'
}

const ORDERS_TABS: OrdersTab[] = [RUNNING_TAB].concat(OC_TABS as OrdersTab[])

interface MirrorPayload {
  ok?: unknown
  items?: Row[]
  total?: unknown
  lastSyncedAt?: unknown
  fetchedAt?: unknown
  fetched?: unknown
  error?: unknown
  notice?: unknown
}

interface TabState {
  /* 首次请求过（决定「尚未加载」还是「加载中…」） */
  requested: boolean
  /* 成功加载过（决定切回 tab 是否复用缓存） */
  loaded: boolean
  loading: boolean
  rows: Row[]
  issue: string
  wrapError: string
  meta: string
}

function blank(meta: string): TabState {
  return { requested: false, loaded: false, loading: false, rows: [], issue: '', wrapError: '', meta: meta }
}

const ui = useUiStore()

const active = ref<OrdersTabName>('running')
const updated = ref(ACC_NA)
const topText = ref('')
const syncing = ref(false)

const tabs = reactive<Record<OcTabName, TabState>>({
  pending: blank('尚未加载'),
  history: blank('尚未加载'),
  positions: blank('尚未加载'),
  fills: blank('尚未加载'),
  borrow: blank('尚未加载'),
  bills: blank('尚未加载')
})

/* 勾选状态：按 tab 分开，切换 tab 不会把别的 tab 的选择带过去 */
const selected = reactive<Record<OcTabName, string[]>>({
  pending: [],
  history: [],
  positions: [],
  fills: [],
  borrow: [],
  bills: []
})

/* 当前 tab 里实际被勾选的行（用 rowKey 对齐，重新加载后自动丢弃已消失的行） */
const selectedRows = computed<Row[]>(() => {
  const name = active.value
  if (name === 'running') return []
  const keys = selected[name]
  if (!keys.length) return []
  return tabs[name].rows.filter((row) => keys.indexOf(ocRowKey(name, row)) >= 0)
})

const selectionSummary = computed(() => {
  const name = active.value === 'running' ? 'pending' : active.value
  return ocSelectionSummary(name, selectedRows.value)
})
const selectionPairs = computed<KvPair[]>(() => ocSelectionPairs(selectionSummary.value))

/* 按日柱：高度按当日净收益绝对值归一，负值用红色 */
const dayBars = computed(() => {
  const days = selectionSummary.value.days
  let max = 0
  for (let i = 0; i < days.length; i++) max = Math.max(max, Math.abs(days[i].netPnl))
  return days.map((d) => ({
    day: d.day,
    netPnl: d.netPnl,
    neg: d.netPnl < 0,
    height: (max > 0 ? Math.max(4, Math.round((Math.abs(d.netPnl) / max) * 56)) : 4) + 'px'
  }))
})

/* ---------------- 运行中的订单 ---------------- */

const runningItems = ref<RunningItem[]>([])
const runningIssues = ref<RunningIssue[]>([])
const runningLoading = ref(false)
const runningRequested = ref(false)
const runningLoaded = ref(false)
const runningError = ref('')
const runningMeta = ref('加载中…')
const runningFilter = ref('all')

const focus = ref<RunningFocus | null>(null)
const equityPoints = ref<RunningEquityPoint[]>([])
const equityLoading = ref(false)
const equityError = ref('')

/* 三个「立即同步」按钮各自的在途状态：互不阻塞，各自禁用自己 */
const syncingRunning = ref(false)
const syncingCurve = ref(false)
const syncingSelection = ref(false)

const focusKey = computed<string>(() => (focus.value ? focus.value.key : ''))

function issueText(issue: RunningIssue): string {
  const kind = issue && issue.kind !== null && issue.kind !== undefined ? String(issue.kind) : ''
  const msg = issue && issue.message !== null && issue.message !== undefined ? String(issue.message) : ''
  return kind ? kind + '：' + msg : msg
}

/* 选中行还在不在：重新加载后行可能消失，此时清掉曲线避免画别人的数据 */
/* 返回选中的运行项是否还在新列表里（调用方据此决定要不要再读曲线） */
function keepFocusIfAlive(items: RunningItem[]): boolean {
  const k = focusKey.value
  if (!k) return false
  let alive = false
  for (let i = 0; i < items.length; i++) {
    const rowKey = items[i] && items[i].key !== undefined && items[i].key !== null ? String(items[i].key) : ''
    if (rowKey === k) {
      alive = true
      break
    }
  }
  if (!alive) {
    focus.value = null
    equityPoints.value = []
    equityError.value = ''
  }
  return alive
}

async function loadEquity(): Promise<void> {
  const f = focus.value
  if (!f) return
  equityLoading.value = true
  equityError.value = ''
  try {
    const data = await apiGet<RunningEquityPayload>(EP.accountRunningEquity, {
      kind: f.kind,
      key: f.key,
      limit: EQUITY_LIMIT
    })
    equityPoints.value = data && Array.isArray(data.points) ? data.points : []
    if (data && data.notice) equityError.value = String(data.notice)
  } catch (err) {
    equityPoints.value = []
    equityError.value = '收益曲线加载失败：' + errMsg(err)
  } finally {
    equityLoading.value = false
  }
}

/* 列表落账：GET /running 与 POST /running/sync 的返回是同一个 data，共用这一段 */
function applyRunning(data: RunningPayload): void {
  runningLoaded.value = true
  runningError.value = ''
  runningItems.value = data && Array.isArray(data.items) ? data.items : []
  runningIssues.value = data && Array.isArray(data.issues) ? data.issues : []
  runningMeta.value = runningMetaText(runningItems.value.length, data && data.total)
  if (!runningIssues.value.length && data && data.notice) topText.value = String(data.notice)
  keepFocusIfAlive(runningItems.value)
  updated.value = '刷新于 ' + fmtTime(Date.now())
}

async function loadRunning(force: boolean): Promise<boolean> {
  if (runningLoading.value) return false
  if (!force && runningLoaded.value) return false
  runningLoading.value = true
  runningRequested.value = true
  if (!runningLoaded.value) runningMeta.value = '加载中…'
  try {
    const data = await apiGet<RunningPayload>(EP.accountRunning, { kind: 'all', limit: RUNNING_LIMIT })
    applyRunning(data)
  } catch (err) {
    runningError.value = runningErrorText(err)
    runningMeta.value = '加载失败'
    topText.value = ''
    return false
  } finally {
    runningLoading.value = false
  }
  if (focus.value && !equityError.value) await loadEquity()
  return true
}

function onFilter(value: string): void {
  runningFilter.value = value
}

function onSelect(row: RunningItem, index: number): void {
  const next = focusOf(row, index)
  if (focus.value && focus.value.key === next.key) {
    focus.value = next
    return
  }
  focus.value = next
  equityPoints.value = []
  equityError.value = ''
  void loadEquity()
}

/* ---------------- 订单中心六个镜像 tab ---------------- */

function st(name: OcTabName): TabState {
  return tabs[name]
}

function colsOf(name: OcTabName): typeof ORDER_EX_COLS {
  if (name === 'positions') return OC_POSITION_COLS
  if (name === 'fills') return OC_FILLS_COLS
  if (name === 'bills') return OC_BILLS_COLS
  if (name === 'borrow') return OC_BORROW_COLS
  return ORDER_EX_COLS
}

function errMsg(err: unknown): string {
  const e = err as { message?: unknown } | null
  return e && e.message ? String(e.message) : String(err)
}

function toggleRow(name: OcTabName, key: string): void {
  const keys = selected[name]
  const i = keys.indexOf(key)
  if (i >= 0) keys.splice(i, 1)
  else keys.push(key)
}

function toggleAll(name: OcTabName, keys: string[]): void {
  selected[name] = keys.slice()
}

function clearSelection(): void {
  const name = active.value
  if (name === 'running') return
  selected[name] = []
}

/* 每个 tab 一个 loader：镜像 tab 走本地库，借币与资金账单走原接口 */
function loadOf(name: OcTabName): Promise<MirrorPayload> {
  switch (name) {
    case 'pending':
      return apiGet<MirrorPayload>(EP.accountExchangeOrders, {
        state: 'pending',
        instType: 'SWAP',
        limit: OC_LIMIT,
        offset: 0
      })
    case 'history':
      return apiGet<MirrorPayload>(EP.accountExchangeOrders, {
        state: 'history',
        instType: 'SWAP',
        limit: OC_LIMIT,
        offset: 0
      })
    case 'positions':
      return apiGet<MirrorPayload>(EP.accountExchangePositions, { instType: 'SWAP', limit: OC_LIMIT, offset: 0 })
    case 'fills':
      return apiGet<MirrorPayload>(EP.accountExchangeFills, { instType: 'SWAP', limit: OC_LIMIT, offset: 0 })
    case 'borrow':
      return apiGet<MirrorPayload>(EP.accountBorrowRepay, { limit: OC_LIMIT })
    case 'bills':
      return apiGet<MirrorPayload>(EP.accountBills, { limit: OC_LIMIT })
    default:
      return Promise.resolve({ items: [] })
  }
}

async function loadTab(name: OcTabName, force: boolean): Promise<void> {
  const s = tabs[name]
  if (s.loading) return
  if (!force && s.loaded) return
  s.loading = true
  s.requested = true
  if (!s.loaded) s.meta = '加载中…'
  let data: MirrorPayload
  try {
    data = await loadOf(name)
  } catch (err) {
    const msg = ocErrorText(name, err)
    s.loading = false
    s.wrapError = msg
    s.meta = '加载失败'
    topText.value = msg
    return
  }
  s.loading = false
  s.loaded = true
  s.wrapError = ''
  topText.value = ''
  s.issue = accIssueText(data)
  s.rows = data && Array.isArray(data.items) ? data.items : []
  /* 重新加载后行可能已变：只保留仍然存在的勾选，避免汇总里出现「看不见的行」 */
  const aliveKeys: Record<string, boolean> = {}
  for (let i = 0; i < s.rows.length; i++) aliveKeys[ocRowKey(name, s.rows[i])] = true
  const kept: string[] = []
  for (let i = 0; i < selected[name].length; i++) {
    const k = selected[name][i]
    if (aliveKeys[k]) kept.push(k)
  }
  selected[name] = kept
  /* 凭证没配时后端只给 notice，这里也要让用户看到原因（否则只剩空态文案） */
  if (!s.issue) topText.value = accNoticeText(data)
  s.meta = ocMetaText(name, s.rows.length, data && data.total, data && data.lastSyncedAt)
  updated.value = '刷新于 ' + fmtTime(Date.now())
}

/* ---------------- 交易所同步 ---------------- */

/* 一次页面访问只自动同步一轮：切进第一个镜像 tab 时同步，之后切 tab 不重复打交易所 */
let syncedOnce = false

function syncCounts(res: MirrorPayload): string {
  const fetched = res && res.fetched && typeof res.fetched === 'object' ? (res.fetched as Record<string, unknown>) : null
  if (!fetched) return ''
  const orders = Number(fetched.pending || 0) + Number(fetched.history || 0)
  return '委托 ' + orders + ' · 仓位 ' + Number(fetched.positions || 0) + ' · 成交 ' + Number(fetched.fills || 0)
}

async function syncMirror(force: boolean): Promise<boolean> {
  if (syncing.value) return false
  syncing.value = true
  try {
    const res = await apiPost<MirrorPayload>(EP.accountExchangeSync, undefined, {
      instType: 'SWAP',
      limit: OC_LIMIT,
      force: force
    })
    if (res && res.ok === false) {
      const error = res.error as { message?: unknown } | null
      ui.toast('同步失败：' + (error && error.message ? String(error.message) : '交易所未返回数据'), 'err')
      return false
    }
    if (force) ui.toast('同步完成：' + (syncCounts(res) || '本地镜像已更新'), 'ok')
    return true
  } catch (err) {
    ui.toast('同步失败：' + errMsg(err), 'err')
    return false
  } finally {
    syncing.value = false
  }
}

/* ---------------- 立即同步（补采样点 / 重取快照） ---------------- */

/* 通知本轮采样结果：sampled>0 补了几个点、0 没点可写、-1 另一轮正在进行 */
function notifySampled(res: RunningSyncPayload): void {
  const n = res && res.sampled !== undefined && res.sampled !== null ? Number(res.sampled) : 0
  if (!isFinite(n)) return
  if (n > 0) {
    ui.toast('已补 ' + n + ' 个收益采样点', 'ok')
    return
  }
  if (n < 0) {
    ui.toast(res.notice ? String(res.notice) : '另一次采样正在进行，本次只重取了列表')
    return
  }
  ui.toast('本轮没采到新的采样点')
}

/* POST /running/sync：补一个曲线采样点后重取列表；失败时 toast 并返回 null */
async function postRunningSync(): Promise<RunningSyncPayload | null> {
  try {
    const res = await apiPost<RunningSyncPayload>(EP.accountRunningSync, undefined, {
      kind: 'all',
      limit: RUNNING_LIMIT
    })
    if (res && res.ok === false) {
      const error = res.error as { message?: unknown } | null
      ui.toast('同步失败：' + (error && error.message ? String(error.message) : '后端未返回运行项'), 'err')
      return null
    }
    return res || null
  } catch (err) {
    ui.toast('同步失败：' + errMsg(err), 'err')
    return null
  }
}

/* 运行中列表卡：补采样点 + 重取列表（选中项还在的话顺带刷新曲线） */
async function forceSyncRunning(): Promise<void> {
  if (syncingRunning.value) return
  syncingRunning.value = true
  runningRequested.value = true
  try {
    const res = await postRunningSync()
    if (!res) return
    applyRunning(res)
    notifySampled(res)
    if (focus.value) await loadEquity()
  } finally {
    syncingRunning.value = false
  }
}

/* 收益曲线卡：同样补一个采样点，然后重读当前选中项的曲线 */
async function forceSyncCurve(): Promise<void> {
  if (syncingCurve.value) return
  syncingCurve.value = true
  try {
    const res = await postRunningSync()
    if (!res) return
    applyRunning(res)
    notifySampled(res)
    if (!focus.value) return
    if (!keepFocusIfAlive(runningItems.value)) {
      ui.toast('选中的运行项已不在列表里，曲线已清空', 'err')
      return
    }
    await loadEquity()
  } finally {
    syncingCurve.value = false
  }
}

/* 勾选汇总卡：先把本地镜像从交易所同步一遍（资金费/手续费都从这里来），再重读当前 tab */
async function forceSyncSelection(): Promise<void> {
  if (syncingSelection.value) return
  const name = active.value
  if (name === 'running') return
  syncingSelection.value = true
  try {
    const ok = await syncMirror(true)
    if (!ok) return
    await loadTab(name, true)
  } finally {
    syncingSelection.value = false
  }
}

async function enterMirror(name: OcTabName): Promise<void> {
  if (!syncedOnce) {
    syncedOnce = true
    await syncMirror(false)
  }
  await loadTab(name, false)
}

function switchTab(name: OrdersTabName): void {
  active.value = name
  if (name === 'running') {
    void loadRunning(false)
    return
  }
  void enterMirror(name)
}

async function refreshNow(): Promise<void> {
  if (active.value === 'running') {
    await loadRunning(true)
    return
  }
  await syncMirror(true)
  await loadTab(active.value, true)
}

/* 首屏只加载运行中的订单；镜像 tab 等用户切过去再同步 + 读库 */
onMounted(() => {
  void loadRunning(false)
})
</script>

<template>
  <section class="page" data-page="orders">
    <div class="page-head">
      <div>
        <h1>我的订单</h1>
        <p class="muted">
           运行中的订单（永续合约 / 永续合约马丁，含收益曲线）+ 订单中心六个 tab：
          委托 / 仓位 / 成交来自交易所并落成本地镜像库，勾选多行可汇总营收；进入镜像 tab 首次自动同步一次。
        </p>
      </div>
      <div class="page-actions">
        <span class="hint" id="orders-updated">{{ updated }}</span>
        <button class="btn btn-sm" type="button" id="orders-refresh" :disabled="syncing" @click="refreshNow">
          {{ syncing ? '同步中…' : '刷新' }}
        </button>
      </div>
    </div>

    <div v-if="topText" class="alert danger" id="orders-error">{{ topText }}</div>

    <div class="tabs" id="orders-tabs" role="tablist">
      <button
        v-for="t in ORDERS_TABS"
        :key="t.name"
        class="tab"
        :class="{ 'is-active': active === t.name }"
        type="button"
        role="tab"
        :aria-selected="active === t.name ? 'true' : 'false'"
        :data-tab="t.name"
        @click="switchTab(t.name)"
      >
        {{ t.label }}
      </button>
    </div>

    <!-- 运行中的订单：两类混排 + 筛选 + 点选看收益曲线 -->
    <div
      class="card tab-panel"
      :class="{ 'is-active': active === 'running' }"
      data-panel="running"
    >
      <div class="card-head">
        <h2>运行中的订单</h2>
        <span class="page-actions">
          <span class="muted" id="orders-running-meta">{{ runningMeta }}</span>
          <button
            class="btn btn-xs"
            type="button"
            id="orders-running-sync"
            :disabled="syncingRunning"
            @click="forceSyncRunning"
          >
            {{ syncingRunning ? '同步中…' : '立即同步' }}
          </button>
        </span>
      </div>
      <p class="hint">
        两类运行项按「占用本金 / 权益 / 已实现 / 未实现 / 总盈亏 / 收益率」统一口径展示；本地影子策略不下真单，只记账在「影子交易」页。点选一行看下方收益曲线。
        <span class="mono">GET /api/v1/account/running?kind=all&amp;limit=100</span>
      </p>
      <div v-for="(issue, i) in runningIssues" :key="i" class="alert danger">{{ issueText(issue) }}</div>
      <div class="table-wrap" id="orders-running-wrap">
        <StateBlock v-if="runningError" kind="error" :text="runningError" />
        <StateBlock v-else-if="!runningRequested" kind="empty" text="尚未加载" />
        <StateBlock v-else-if="runningLoading && !runningLoaded" kind="loading" text="加载中…" />
        <RunningTable
          v-else
          :rows="runningItems"
          :filter="runningFilter"
          :selected-key="focusKey"
          @filter="onFilter"
          @select="onSelect"
        />
      </div>
      <RunningEquityChart
        :focus="focus"
        :points="equityPoints"
        :loading="equityLoading"
        :error="equityError"
        :syncing="syncingCurve"
        @sync="forceSyncCurve"
      />
    </div>

    <!-- 订单中心六个 tab（原「订单中心」页并入） -->
    <div
      v-for="t in OC_TABS"
      :key="t.name"
      class="card tab-panel"
      :class="{ 'is-active': active === t.name }"
      :data-panel="t.name"
    >
      <div class="card-head">
        <h2>{{ t.title }}</h2>
        <span class="muted" :id="'orders-' + t.name + '-meta'">{{ st(t.name).meta }}</span>
      </div>
      <p class="hint">{{ t.desc }} <span class="mono">{{ t.hint }}</span></p>

      <div class="table-wrap" :id="'orders-' + t.name + '-wrap'">
        <StateBlock v-if="st(t.name).wrapError" kind="error" :text="st(t.name).wrapError" />
        <StateBlock v-else-if="!st(t.name).requested" kind="empty" text="尚未加载" />
        <StateBlock v-else-if="st(t.name).loading && !st(t.name).loaded" kind="loading" text="加载中…" />
        <div v-else-if="st(t.name).issue" class="alert danger">{{ st(t.name).issue }}</div>

        <DataTable
          v-else
          :cols="colsOf(t.name)"
          :rows="st(t.name).rows"
          :empty-text="OC_EMPTY[t.name]"
          :selectable="isMirrorTab(t.name)"
          :selected="selected[t.name]"
          :row-key="(row: Row) => ocRowKey(t.name, row)"
          @toggle="(key: string) => toggleRow(t.name, key)"
          @toggle-all="(keys: string[]) => toggleAll(t.name, keys)"
        />
      </div>
    </div>

    <div v-if="selectedRows.length" id="oc-selection" class="card">
      <div class="card-head">
        <h2>已选 {{ selectedRows.length }} 笔 · 营收汇总</h2>
        <span class="page-actions">
          <button
            class="btn btn-xs"
            type="button"
            id="oc-selection-sync"
            :disabled="syncingSelection"
            @click="forceSyncSelection"
          >
            {{ syncingSelection ? '同步中…' : '立即同步' }}
          </button>
          <button class="btn btn-xs" type="button" id="oc-selection-clear" @click="clearSelection">清空勾选</button>
        </span>
      </div>
      <div class="oc-selection-grid">
        <div class="kv-grid" id="oc-selection-kv">
          <div v-for="p in selectionPairs" :key="p.key" class="kv">
            <span class="kv-key">{{ p.key }}</span>
            <span class="kv-val" v-html="p.html"></span>
          </div>
        </div>
        <div>
          <div class="oc-selection-sub">按合约分组（{{ selectionSummary.byInst.length }}）</div>
          <table id="oc-selection-inst">
            <thead>
              <tr>
                <th>合约 instId</th>
                <th class="num">笔数</th>
                <th class="num">净收益</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in selectionSummary.byInst" :key="row.instId">
                <td><span class="mono">{{ row.instId }}</span></td>
                <td class="num">{{ accInt(row.count) }}</td>
                <td class="num" v-html="accPnl(row.netPnl)"></td>
              </tr>
            </tbody>
          </table>
          <div class="oc-selection-sub">按日净收益（{{ dayBars.length }}）</div>
          <div class="oc-days" id="oc-selection-days">
            <div v-for="bar in dayBars" :key="bar.day" class="oc-day">
              <span class="oc-day-bar" :class="{ 'val-neg': bar.neg }" :style="{ height: bar.height }"></span>
              <span class="mono">{{ bar.day.slice(5) }}</span>
              <span v-html="accPnl(bar.netPnl)"></span>
            </div>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>
