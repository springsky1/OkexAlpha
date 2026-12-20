<script setup lang="ts">
import { reactive, ref } from 'vue'
import { apiGet } from '../api/client'
import { EP } from '../api/endpoints'
import { useUiStore } from '../stores/ui'
import DataTable from '../components/DataTable.vue'
import StateBlock from '../components/StateBlock.vue'
import AppPager from '../components/AppPager.vue'
import { bindFormQuery, useQueryNumber, useQueryString, useQueryWriter } from '../composables/useRouteQuery'
import {
  COIN_COLS,
  INST_COLS,
  INST_STATE_OPTIONS,
  INST_TYPE_OPTIONS,
  LIMIT_OPTIONS,
  buildCoinsParams,
  buildInstParams,
  pageSummary
} from './data/dataQuery'

const ui = useUiStore()

/* channel 下拉（legacy index.html #coins-channel） */
const COIN_CHANNELS = ['SPOT', 'MARGIN', 'SWAP', 'FUTURES', 'OPTION']

/* ---------- 两个表格各自的表单 + 结果状态 ---------- */
type Phase = 'idle' | 'loading' | 'ok' | 'empty' | 'error'
interface TableState {
  phase: Phase
  fail: string
  summary: string
  rows: any[]
  offset: number
  busy: boolean
  error: string
}

function freshTable(): TableState {
  return { phase: 'idle', fail: '', summary: '尚未查询', rows: [], offset: 0, busy: false, error: '' }
}

const coinsForm = reactive({ channel: '', q: '', limit: 50 })
const instForm = reactive({ instType: '', baseCcy: '', state: '', limit: 50 })
const coinsState = reactive<TableState>(freshTable())
const instState = reactive<TableState>(freshTable())
const activeTab = useQueryString<'coins' | 'instruments'>('tab', 'coins', ['coins', 'instruments'])
const writeQuery = useQueryWriter()
bindFormQuery(coinsForm, {
  channel: { key: 'channel' },
  q: { key: 'q' },
  limit: { key: 'coinsLimit', defaultValue: '50' }
})
bindFormQuery(instForm, {
  instType: { key: 'instType' },
  baseCcy: { key: 'baseCcy' },
  state: { key: 'state' },
  limit: { key: 'instLimit', defaultValue: '50' }
})
const coinsUpdatedAt = ref('')
const instUpdatedAt = ref('')
coinsState.offset = useQueryNumber('coinsOffset', 0, { min: 0, integer: true }).value
instState.offset = useQueryNumber('instOffset', 0, { min: 0, integer: true }).value
let coinsRequestId = 0
let instRequestId = 0
let coinsLoadedQuery = ''
let instLoadedQuery = ''

const coinPrimaryCols = COIN_COLS.slice(0, 5).map((col, i) => ({ ...col, title: ['币种', '可用市场', '角色', '计价币种', '品种数'][i] }))
const instPrimaryCols = INST_COLS.slice(0, 5).map((col, i) => ({ ...col, title: ['合约', '类型', '基础币', '计价币', '状态'][i] }))
const coinDetailCols = COIN_COLS.slice(5).map((col, i) => ({ ...col, title: ['现货品种数', '永续品种数', '交割品种数', '期权品种数', '杠杆品种数'][i] }))
const instDetailCols = INST_COLS.slice(5).map((col, i) => ({ ...col, title: ['合约面值', '合约乘数', '最大杠杆', '价格精度', '数量精度', '上市时间'][i] }))

function queryKey(kind: 'coins' | 'instruments'): string {
  return kind === 'coins'
    ? JSON.stringify([coinsForm.channel, coinsForm.q.trim(), coinsForm.limit])
    : JSON.stringify([instForm.instType, instForm.baseCcy.trim(), instForm.state, instForm.limit])
}

function rangeText(state: TableState): string {
  return state.rows.length ? `记录 ${state.offset + 1}–${state.offset + state.rows.length} 条 · 本页 ${state.rows.length} 条` : '本页无数据'
}

/* ---------- 币种 ---------- */
async function loadCoins() {
  const requestId = ++coinsRequestId
  const key = queryKey('coins') + ':' + coinsState.offset
  if (coinsLoadedQuery && coinsLoadedQuery !== key) {
    coinsState.rows = []
    coinsUpdatedAt.value = ''
    coinsState.summary = '尚未查询'
  }
  coinsState.error = ''
  coinsState.busy = true
  if (!coinsUpdatedAt.value) coinsState.phase = 'loading'
  try {
    const data = await apiGet<any[]>(
      EP.coins,
      buildCoinsParams({ channel: coinsForm.channel, q: coinsForm.q, limit: coinsForm.limit, offset: coinsState.offset })
    )
    const list = Array.isArray(data) ? data : []
    if (requestId !== coinsRequestId) return
    coinsState.rows = list
    coinsLoadedQuery = key
    coinsUpdatedAt.value = new Date().toLocaleString()
    coinsState.phase = list.length ? 'ok' : 'empty'
    coinsState.summary = pageSummary(list.length, coinsForm.limit)
    ui.touchRefresh()
  } catch (err: any) {
    if (requestId !== coinsRequestId) return
    const msg = err && err.message ? err.message : String(err)
    coinsState.fail = msg
    if (!coinsUpdatedAt.value) coinsState.phase = 'error'
    coinsState.error = msg
    ui.toast('加载币种失败：' + msg, 'err')
  } finally {
    if (requestId === coinsRequestId) coinsState.busy = false
  }
}

/* 提交 / 换每页条数 / 翻页都要重新查询（legacy initDataPage 的三个监听器） */
function onCoinsSubmit() {
  coinsState.offset = 0
  writeQuery({ coinsOffset: null })
  void loadCoins()
}

function onCoinsLimitChange(e: Event) {
  coinsForm.limit = Number((e.target as HTMLSelectElement).value) || 50
  coinsState.offset = 0
  writeQuery({ coinsOffset: null })
  void loadCoins()
}

function onCoinsPage(offset: number) {
  coinsState.offset = offset
  writeQuery({ coinsOffset: offset || null })
  void loadCoins()
}

/* ---------- 品种 ---------- */
async function loadInstruments() {
  const requestId = ++instRequestId
  const key = queryKey('instruments') + ':' + instState.offset
  if (instLoadedQuery && instLoadedQuery !== key) {
    instState.rows = []
    instUpdatedAt.value = ''
    instState.summary = '尚未查询'
  }
  instState.error = ''
  instState.busy = true
  if (!instUpdatedAt.value) instState.phase = 'loading'
  try {
    const data = await apiGet<any[]>(
      EP.instruments,
      buildInstParams({
        instType: instForm.instType,
        baseCcy: instForm.baseCcy,
        state: instForm.state,
        limit: instForm.limit,
        offset: instState.offset
      })
    )
    const list = Array.isArray(data) ? data : []
    if (requestId !== instRequestId) return
    instState.rows = list
    instLoadedQuery = key
    instUpdatedAt.value = new Date().toLocaleString()
    instState.phase = list.length ? 'ok' : 'empty'
    instState.summary = pageSummary(list.length, instForm.limit)
    ui.touchRefresh()
  } catch (err: any) {
    if (requestId !== instRequestId) return
    const msg = err && err.message ? err.message : String(err)
    instState.fail = msg
    if (!instUpdatedAt.value) instState.phase = 'error'
    instState.error = msg
    ui.toast('加载品种失败：' + msg, 'err')
  } finally {
    if (requestId === instRequestId) instState.busy = false
  }
}

function onInstSubmit() {
  instState.offset = 0
  writeQuery({ instOffset: null })
  void loadInstruments()
}

function onInstLimitChange(e: Event) {
  instForm.limit = Number((e.target as HTMLSelectElement).value) || 50
  instState.offset = 0
  writeQuery({ instOffset: null })
  void loadInstruments()
}

function onInstPage(offset: number) {
  instState.offset = offset
  writeQuery({ instOffset: offset || null })
  void loadInstruments()
}
</script>

<template>
  <section class="page" data-page="data">
    <div class="page-head">
      <div>
        <h1>数据浏览</h1>
        <p class="muted">按条件浏览币种与品种数据；记录位置和条数仅代表当前页。</p>
      </div>
    </div>

    <div class="data-tabs" role="tablist" aria-label="数据类型">
      <button type="button" role="tab" :aria-selected="activeTab === 'coins'" @click="activeTab = 'coins'">币种</button>
      <button type="button" role="tab" :aria-selected="activeTab === 'instruments'" @click="activeTab = 'instruments'">品种</button>
    </div>

    <template v-if="activeTab === 'coins'">
    <form class="card" novalidate @submit.prevent="onCoinsSubmit">
      <div class="card-head"><h2>币种 coins</h2><span class="muted">GET /api/v1/coins</span></div>
      <div class="form-grid form-grid-tight">
        <div class="field">
          <label for="coins-channel">channel</label>
          <select id="coins-channel" v-model="coinsForm.channel">
            <option value="">全部</option>
            <option v-for="c in COIN_CHANNELS" :key="c" :value="c">{{ c }}</option>
          </select>
        </div>
        <div class="field">
          <label for="coins-q">q（币种模糊匹配）</label>
          <input id="coins-q" v-model="coinsForm.q" type="text" placeholder="BTC" autocomplete="off">
        </div>
        <div class="field">
          <label for="coins-limit">每页条数</label>
          <select id="coins-limit" :value="String(coinsForm.limit)" @change="onCoinsLimitChange">
            <option v-for="n in LIMIT_OPTIONS" :key="n" :value="String(n)">{{ n }}</option>
          </select>
        </div>
      </div>
      <div class="form-actions">
        <div class="quick-group"></div>
        <div class="btn-group">
          <button class="btn btn-primary" type="submit" :disabled="coinsState.busy" :aria-busy="coinsState.busy ? 'true' : 'false'">查询</button>
        </div>
      </div>
    </form>

    <div v-if="coinsState.error" class="alert danger">{{ coinsState.error }}<span v-if="coinsUpdatedAt"> · 保留上次成功结果（更新于 {{ coinsUpdatedAt }}）</span></div>

    <div class="card">
      <div class="card-head"><h2>币种列表</h2><span class="muted">{{ rangeText(coinsState) }}<template v-if="coinsUpdatedAt"> · 更新于 {{ coinsUpdatedAt }}</template></span></div>
      <StateBlock v-if="coinsState.phase === 'loading'" kind="loading" text="加载中…" />
      <StateBlock v-else-if="coinsState.phase === 'error'" kind="error" :text="'加载失败：' + coinsState.fail" retry-text="重试" @retry="onCoinsSubmit" />
      <StateBlock v-else-if="coinsState.phase === 'idle'" kind="empty" text="尚未查询" />
      <template v-else-if="coinsState.phase === 'ok'">
        <div class="table-wrap">
          <DataTable :cols="coinPrimaryCols" :rows="coinsState.rows" empty-text="暂无数据" />
          <details v-if="coinsState.rows.length" class="data-details"><summary>更多币种字段</summary><DataTable :cols="coinDetailCols" :rows="coinsState.rows" /></details>
        </div>
      </template>
      <template v-else>
        <p class="muted data-empty">本页无数据</p>
      </template>
      <AppPager :offset="coinsState.offset" :limit="coinsForm.limit" :total="coinsState.offset + coinsState.rows.length + (coinsState.rows.length >= coinsForm.limit ? 1 : 0)" @change="onCoinsPage" />
    </div>
    </template>

    <template v-else>
    <form class="card" novalidate @submit.prevent="onInstSubmit">
      <div class="card-head"><h2>品种 instruments</h2><span class="muted">GET /api/v1/instruments</span></div>
      <div class="form-grid form-grid-tight">
        <div class="field">
          <label for="inst-type">instType</label>
          <select id="inst-type" v-model="instForm.instType">
            <option value="">全部</option>
            <option v-for="o in INST_TYPE_OPTIONS" :key="o.value" :value="o.value">{{ o.label }}</option>
          </select>
        </div>
        <div class="field">
          <label for="inst-base">baseCcy</label>
          <input id="inst-base" v-model="instForm.baseCcy" type="text" placeholder="BTC" autocomplete="off">
        </div>
        <div class="field">
          <label for="inst-state">state</label>
          <select id="inst-state" v-model="instForm.state">
            <option value="">全部</option>
            <option v-for="s in INST_STATE_OPTIONS" :key="s" :value="s">{{ s }}</option>
          </select>
        </div>
        <div class="field">
          <label for="inst-limit">每页条数</label>
          <select id="inst-limit" :value="String(instForm.limit)" @change="onInstLimitChange">
            <option v-for="n in LIMIT_OPTIONS" :key="n" :value="String(n)">{{ n }}</option>
          </select>
        </div>
      </div>
      <div class="form-actions">
        <div class="quick-group"></div>
        <div class="btn-group">
          <button class="btn btn-primary" type="submit" :disabled="instState.busy" :aria-busy="instState.busy ? 'true' : 'false'">查询</button>
        </div>
      </div>
    </form>

    <div v-if="instState.error" class="alert danger">{{ instState.error }}<span v-if="instUpdatedAt"> · 保留上次成功结果（更新于 {{ instUpdatedAt }}）</span></div>

    <div class="card">
      <div class="card-head"><h2>品种列表</h2><span class="muted">{{ rangeText(instState) }}<template v-if="instUpdatedAt"> · 更新于 {{ instUpdatedAt }}</template></span></div>
      <StateBlock v-if="instState.phase === 'loading'" kind="loading" text="加载中…" />
      <StateBlock v-else-if="instState.phase === 'error'" kind="error" :text="'加载失败：' + instState.fail" retry-text="重试" @retry="onInstSubmit" />
      <StateBlock v-else-if="instState.phase === 'idle'" kind="empty" text="尚未查询" />
      <template v-else-if="instState.phase === 'ok'">
        <div class="table-wrap">
          <DataTable :cols="instPrimaryCols" :rows="instState.rows" empty-text="暂无数据" />
          <details v-if="instState.rows.length" class="data-details"><summary>更多品种字段</summary><DataTable :cols="instDetailCols" :rows="instState.rows" /></details>
        </div>
      </template>
      <template v-else>
        <p class="muted data-empty">本页无数据</p>
      </template>
      <AppPager :offset="instState.offset" :limit="instForm.limit" :total="instState.offset + instState.rows.length + (instState.rows.length >= instForm.limit ? 1 : 0)" @change="onInstPage" />
    </div>
    </template>
  </section>
</template>

<style scoped>
.data-tabs { display: flex; gap: .5rem; margin: 0 0 1rem; border-bottom: 1px solid var(--color-border); }
.data-tabs button { border: 0; border-bottom: 2px solid transparent; background: transparent; padding: .65rem 1rem; color: var(--color-text-muted); cursor: pointer; }
.data-tabs button[aria-selected="true"] { color: var(--color-text); border-bottom-color: var(--color-brand); font-weight: 600; }
.data-details { margin-top: .75rem; }
.data-details summary { cursor: pointer; padding: .5rem 0; }
.data-empty { padding: .5rem 0; }
@media (max-width: 640px) {
  .data-tabs button { flex: 1; }
  :deep(.form-grid) { grid-template-columns: minmax(0, 1fr); }
  :deep(.table-wrap) { max-width: 100%; overflow-x: auto; }
}
</style>
