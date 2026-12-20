<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useSectionRead } from '../composables/useSectionRead'
import { apiGet } from '../api/client'
import { EP } from '../api/endpoints'
import { esc, fmtTime, isNil } from '../lib/format'
import { useUiStore } from '../stores/ui'
import DataTable from '../components/DataTable.vue'
import MetricStrip from '../components/MetricStrip.vue'
import { assetDistribution, direction, numeric, positionCols, sortedRows } from './account/overview'
import StateBlock from '../components/StateBlock.vue'
import {
  ACC_BALANCE_COLS,
  ACC_NA,
  accBool,
  accInt,
  accIssueText,
  accMoney,
  accPct,
  accNum,
  accNoticeText,
  accTime,
  kv,
  kvHtml,
  type AccountBalance,
  type AccountPositions,
  type AccountSummary,
  type KvPair
} from './account/acc'

const ui = useUiStore()

function useAccountRead<T>(name: string, path: string, params?: Record<string, string>) {
  const section = useSectionRead<T>()
  function reload() {
    return section.load(path, async signal => {
      const payload = await apiGet<T>(path, params, signal)
      if (!payload || typeof payload !== 'object') throw new Error('响应数据缺失')
      const issue = accIssueText(payload)
      if (issue) throw new Error(issue)
      if (path !== EP.accountSummary) {
        if ('configured' in payload && payload.configured === false) {
          throw new Error(accNoticeText(payload) || '未配置完整凭证，交易所数据不可用')
        }
        const field = path === EP.accountBalance ? 'details' : 'items'
        const rows = (payload as Record<string, unknown>)[field]
        if (!Array.isArray(rows) || rows.some(row => !row || typeof row !== 'object')) {
          throw new Error(accNoticeText(payload) || `${name}明细缺失`)
        }
      }
      return payload
    })
  }
  const time = computed(() => {
    if (!section.updated.value) return ACC_NA
    const label = section.error.value || section.loading.value ? '上次成功 ' : '更新于 '
    return label + fmtTime(section.updated.value)
  })
  return { ...section, name, time, reload }
}

const account = useAccountRead<AccountSummary>('账户信息', EP.accountSummary)
const wallet = useAccountRead<AccountBalance>('余额', EP.accountBalance)
const swaps = useAccountRead<AccountPositions>('持仓', EP.accountPositions, { instType: 'SWAP' })
const { data: summary, error: summaryError, time: summaryTime } = account
const { data: balance, error: balanceError, time: balanceTime } = wallet
const { data: positions, error: positionsError, time: positionsTime } = swaps
const sections = [account, wallet, swaps]
const busy = computed(() => sections.some(section => section.loading.value))
const failures = computed(() => sections.filter(section => section.error.value))
const topError = computed(() => [...new Set(failures.value.map(section => section.error.value))].join('；'))
const updated = computed(() => {
  const latest = Math.max(...sections.map(section => section.updated.value))
  return latest ? '最近读取 ' + fmtTime(latest) : busy.value ? '读取中…' : '暂无成功记录'
})

/* 模式 / 凭证 / 抓取时间一行摘要 */
const summaryHead = computed(() => {
  const s = summary.value
  if (!s) return ''
  return (
    '模式 ' + (isNil(s.mode) ? ACC_NA : String(s.mode)) +
    ' · 凭证已配置 ' + (s.configured ? '是' : '否') +
    ' · 抓取时间 ' + accTime(s.fetchedAt)
  )
})

const summaryNotice = computed(() => accNoticeText(summary.value))

function masked(value: unknown): string {
  if (isNil(value)) return ACC_NA
  const text = String(value)
  return /^[^*]{0,4}\*{3,}[^*]{0,4}$/.test(text) ? text : '****'
}

const summaryPairs = computed<KvPair[]>(() => {
  const s = summary.value || {}
  const cred = s.credentials || {}
  const acc = s.account || {}
  return [
    kv('凭证标签 label', cred.label),
    kvHtml('apiKey（脱敏）', '<span class="mono">' + esc(masked(cred.apiKey)) + '</span>'),
    kv('apiKey 已配置', cred.apiKeyConfigured),
    kv('secretKey 已配置', cred.secretKeyConfigured),
    kv('passphrase 已配置', cred.passphraseConfigured),
    kv('凭证来源 source', cred.source),
    kv('权限 perm', acc.perm),
    kv('账户模式 acctLv', acc.acctLv),
    kv('持仓模式 posMode', acc.posMode),
    kv('自成交保护 acctStpMode', acc.acctStpMode),
    kvHtml('自动借币 autoLoan', '<span>' + esc(accBool(acc.autoLoan)) + '</span>'),
    kvHtml('uid（脱敏）', '<span class="mono">' + esc(masked(acc.uid)) + '</span>'),
    kvHtml('主账户 mainUid（脱敏）', '<span class="mono">' + esc(masked(acc.mainUid)) + '</span>'),
    kv('KYC 等级 kycLv', acc.kycLv),
    kv('等级 level', acc.level)
  ]
})

const permissionNote = computed(() => {
  const s = summary.value
  return s && !isNil(s.permissionNote) ? String(s.permissionNote) : ''
})

const balanceDetails = computed(() => (balance.value && Array.isArray(balance.value.details) ? balance.value.details : []))

const balanceCols = [
  { ...ACC_BALANCE_COLS[0], title: '币种' },
  { ...ACC_BALANCE_COLS[2], title: '折算权益（USD）' },
  { ...ACC_BALANCE_COLS[1], title: '权益（原币）' },
  { ...ACC_BALANCE_COLS[4], title: '可用余额' },
  { ...ACC_BALANCE_COLS[8], title: '浮动盈亏（原币）' },
  { ...ACC_BALANCE_COLS[3], title: '现金余额' },
  { ...ACC_BALANCE_COLS[5], title: '可用权益' },
  { ...ACC_BALANCE_COLS[6], title: '冻结余额' },
  { ...ACC_BALANCE_COLS[7], title: '挂单冻结' },
  { ...ACC_BALANCE_COLS[9], title: '负债浮盈亏' },
  { ...ACC_BALANCE_COLS[10], title: '折扣权益（USD）' }
]

const balancePairs = computed<KvPair[]>(() => {
  const d = balance.value || {}
  return [
    kv('总权益 totalEq', accMoney(d.totalEq)),
    kv('isoEq', accMoney(d.isoEq)),
    kv('adjEq', accMoney(d.adjEq)),
    kv('availEq', accMoney(d.availEq)),
    kv('保证金率 mgnRatio', accNum(d.mgnRatio)),
    kv('初始保证金 imr', accMoney(d.imr)),
    kv('维持保证金 mmr', accMoney(d.mmr)),
    kv('名义 notionalUsd', accMoney(d.notionalUsd)),
    kv('更新时间 uTime', accTime(d.uTime)),
    kv('币种数 details', accInt(balanceDetails.value.length))
  ]
})

const positionRows = computed(() => (positions.value && Array.isArray(positions.value.items) ? positions.value.items : []))

const positionQuery = ref('')
const positionSort = ref('notionalUsd-desc')
const visiblePositions = computed(() => {
  const query = positionQuery.value.trim().toLowerCase()
  const rows = positionRows.value.filter(row => [row.instId, row.posSide, direction(row)]
    .some(value => String(value ?? '').toLowerCase().includes(query)))
  return sortedRows(rows, positionSort.value)
})

const balanceQuery = ref('')
const balanceSort = ref('eqUsd-desc')
const exactCoin = ref(false)
const coinInput = ref<HTMLInputElement>()
function selectCoin(ccy: string) {
  balanceQuery.value = ccy
  exactCoin.value = true
  coinInput.value?.focus()
}
const visibleBalance = computed(() => {
  const query = balanceQuery.value.trim().toUpperCase()
  const rows = balanceDetails.value.filter(row => {
    const coin = String(row.ccy ?? '').trim().toUpperCase()
    return exactCoin.value ? coin === query : coin.includes(query)
  })
  return sortedRows(rows, balanceSort.value)
})
const distribution = computed(() => assetDistribution(balanceDetails.value))
const metrics = computed(() => {
  const total = numeric(balance.value?.totalEq)
  const hasDetails = Array.isArray(balance.value?.details)
  const hasItems = Array.isArray(positions.value?.items)
  return [
    { label: '账户总权益', value: total === null ? ACC_NA : accMoney(total) + ' USD', hint: balanceTime.value },
    { label: '有效币种数', value: hasDetails ? distribution.value.parts.length : ACC_NA, hint: '美元折算权益大于 0' },
    { label: '永续持仓数', value: hasItems ? positionRows.value.length : ACC_NA, hint: `已加载 · ${positionsTime.value}` }
  ]
})

async function refreshNow() {
  if (busy.value) return
  const success = await Promise.all(sections.map(section => section.reload()))
  if (success.every(Boolean)) ui.toast('账户数据已刷新', 'ok')
  else if (topError.value) ui.toast('刷新完成，但有接口失败', 'err')
}

onMounted(() => {
  for (const section of sections) void section.reload()
})
</script>

<template>
  <section class="page" data-page="account">
    <div class="page-head">
      <div>
        <h1>账户概览</h1>
        <p class="muted">OKX 只读 · 不会下单、撤单或划转</p>
      </div>
      <div class="page-actions">
        <span class="hint" id="account-updated">{{ updated }}</span>
        <button class="btn btn-sm" type="button" id="account-refresh" :aria-busy="busy ? 'true' : undefined" :disabled="busy" @click="refreshNow">刷新</button>
      </div>
    </div>

    <div v-if="topError" class="alert danger" id="account-error" role="alert">
      部分数据加载失败：{{ topError }}
      <button v-for="section in failures" :key="section.name" type="button" class="btn btn-sm"
        @click="section.reload()" :aria-label="`重试${section.name}`">重试{{ section.name }}</button>
    </div>

    <MetricStrip :items="metrics" />

    <section class="card distribution" aria-label="资产分布" v-if="balance">
      <div class="card-head">
        <h2>资产分布</h2>
        <span class="muted">正折算权益合计 {{ accMoney(distribution.total) }} USD</span>
      </div>
      <p v-if="distribution.total" class="hint">占比按已加载币种的正折算权益计算，选择币种查看余额。</p>
      <p v-else class="hint">没有正数美元折算权益，无法计算占比。</p>
      <div class="shares">
        <button v-for="part in distribution.parts" :key="part.ccy" type="button" class="share"
          :aria-pressed="exactCoin && balanceQuery === part.ccy" @click="selectCoin(part.ccy)">
          <strong>{{ part.ccy }}</strong>
          <span class="track"><span :style="{ width: part.ratio * 100 + '%' }"></span></span>
          <span>{{ accMoney(part.usd) }} USD</span>
          <strong>{{ accPct(part.ratio) }}</strong>
        </button>
      </div>
      <p v-if="distribution.debt.length" class="hint">负债 · {{ distribution.debt.join('、') }}</p>
      <p v-if="distribution.zero.length" class="hint">零权益 · {{ distribution.zero.join('、') }}</p>
      <p v-if="distribution.missing.length" class="hint">缺失折算权益或币种 · {{ distribution.missing.join('、') }}</p>
    </section>

    <div class="card balance">
      <div class="card-head">
        <h2>账户余额</h2>
        <span v-if="balance" class="muted">显示 {{ visibleBalance.length }} / 已加载 {{ balanceDetails.length }}</span>
      </div>
      <div v-if="balance" class="filters">
        <input ref="coinInput" v-model="balanceQuery" type="text" aria-label="搜索币种" placeholder="搜索币种" @input="exactCoin = false" />
        <select v-model="balanceSort" aria-label="余额排序">
          <option value="eqUsd-desc">折算权益从高到低</option>
          <option value="eqUsd-asc">折算权益从低到高</option>
          <option value="ccy-asc">币种 A–Z</option>
        </select>
        <button v-if="balanceQuery" type="button" class="btn btn-sm" @click="balanceQuery = ''; exactCoin = false">清除</button>
      </div>
      <div id="account-balance">
        <p class="hint">{{ balanceTime }}</p>
        <div v-if="balanceError" class="alert danger">余额加载失败：{{ balanceError }}</div>
        <StateBlock v-else-if="!balance" kind="loading" text="加载中…" />
        <details v-if="balance">
          <summary>保证金与其他余额指标</summary>
          <div class="kv-grid">
            <div v-for="p in balancePairs" :key="p.key" class="kv">
              <span class="kv-key">{{ p.key }}</span>
              <span class="kv-val" v-html="p.html"></span>
            </div>
          </div>
        </details>
      </div>
      <div id="account-balance-table" class="table-wrap">
        <StateBlock v-if="balanceError && !balance" kind="empty" text="余额明细不可用" />
        <StateBlock v-else-if="!balance" kind="loading" text="加载中…" />
        <DataTable v-else :cols="balanceCols" :rows="visibleBalance"
          :empty-text="balanceQuery ? '未找到匹配币种' : '账户下暂无币种余额'" />
      </div>
    </div>

    <div class="card">
      <div class="card-head">
        <h2>永续持仓</h2>
        <span v-if="positions" class="muted">显示 {{ visiblePositions.length }} / 已加载 {{ positionRows.length }}</span>
      </div>
      <div v-if="positions" class="filters">
        <input v-model="positionQuery" type="text" aria-label="搜索合约或方向" placeholder="搜索合约或方向" />
        <select v-model="positionSort" aria-label="持仓排序">
          <option value="notionalUsd-desc">名义价值从高到低</option>
          <option value="notionalUsd-asc">名义价值从低到高</option>
          <option value="uplRatio-desc">浮盈亏率从高到低</option>
          <option value="uplRatio-asc">浮盈亏率从低到高</option>
          <option value="instId-asc">合约 A–Z</option>
        </select>
        <button v-if="positionQuery" type="button" class="btn btn-sm" @click="positionQuery = ''">清除</button>
      </div>
      <div id="account-positions" class="table-wrap">
        <p class="hint">{{ positionsTime }}</p>
        <div v-if="positionsError" class="alert danger">持仓加载失败：{{ positionsError }}</div>
        <StateBlock v-else-if="!positions" kind="loading" text="加载中…" />
        <DataTable v-if="positions" :cols="positionCols" :rows="visiblePositions"
          :empty-text="positionQuery ? '未找到匹配持仓' : '当前无持仓'" />
      </div>
    </div>

    <details id="account-summary" class="card">
      <summary>凭证与账户 · 脱敏展示</summary>
      <p class="hint">{{ summaryTime }}</p>
      <div v-if="summaryError" class="alert danger">账户信息加载失败：{{ summaryError }}</div>
      <StateBlock v-if="!summary && !summaryError" kind="loading" text="加载中…" />
      <template v-if="summary">
        <p class="hint">{{ summaryHead }}</p>
        <div v-if="summaryNotice" class="alert danger">{{ summaryNotice }}</div>
        <div class="kv-grid">
          <div v-for="p in summaryPairs" :key="p.key" class="kv">
            <span class="kv-key">{{ p.key }}</span>
            <span class="kv-val" v-html="p.html"></span>
          </div>
        </div>
        <p v-if="permissionNote" class="hint">{{ permissionNote }}</p>
      </template>
    </details>
  </section>
</template>

<style scoped>
.page { min-width: 0; }
#account-balance details { margin: 10px 0; }
#account-error .btn { margin-inline-start: 8px; }
.table-wrap { max-width: 100%; }
@media (min-width: 1220px) {
  .page { display: grid; grid-template-columns: minmax(0, 4fr) minmax(0, 5fr); column-gap: var(--space-7); align-items: start; }
  .page > * { grid-column: 1 / -1; min-width: 0; }
  .page > .distribution { grid-column: 1; }
  .page > .distribution + .balance { grid-column: 2; }
}
@media (max-width: 640px) {
  .kv-grid { grid-template-columns: minmax(0, 1fr); }
  .card { padding: var(--space-5); }
}
summary { font-weight: 600; cursor: pointer; }
details[open] > summary { margin-bottom: 12px; }
.kv-val, .hint, .alert { overflow-wrap: anywhere; }
.filters { display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.filters input, .filters select { min-width: 0; flex: 1 1 140px; }
.share[aria-pressed="true"] { background: var(--brand-soft); }
.shares { max-height: 240px; overflow-y: auto; }
.share {
  display: grid; grid-template-columns: 5em minmax(36px, 1fr) 11em 6em; align-items: center; gap: 12px;
  width: 100%; padding: 10px 4px; border: 0; border-radius: 6px; background: none; cursor: pointer;
  color: var(--text); text-align: right; font: inherit; font-variant-numeric: tabular-nums; overflow-wrap: anywhere;
}
.share strong:first-child { text-align: left; }
.share:hover, .share:focus-visible { background: var(--brand-soft); }
.track, .track span { display: block; height: 8px; border-radius: 4px; background: var(--panel-alt); }
.track span { background: var(--brand); }
@media (max-width: 640px) {
  .share { grid-template-columns: 1fr auto auto; gap: 6px; }
  .track { grid-column: 1 / -1; grid-row: 2; }
}
</style>
