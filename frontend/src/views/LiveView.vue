<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { esc, fmtInt, fmtTime } from '../lib/format'
import { useUiStore } from '../stores/ui'
import { usePolling } from '../composables/usePolling'
import { useSectionRead } from '../composables/useSectionRead'
import DataTable from '../components/DataTable.vue'
import StateBlock from '../components/StateBlock.vue'
import InstPicker from '../components/InstPicker.vue'
import type { Col } from './shadow/logic'
import MetricStrip from '../components/MetricStrip.vue'
import {
  LIVE_POLL_MS,
  MODE_REAL_CONFIRM,
  TRADING_MODES,
  buildOrderBody,
  confirmBodyHtml,
  liveAccountModel,
  liveCapEntries,
  liveChecks,
  liveChecksMeta,
  liveDynamicCols,
  isTradingMode,
  liveBlockerHtml,
  modeConfirmHtml,
  modeSwitchBody,
  modeSwitchError,
  modeView,
  orderErrorHtml,
  orderResultHtml,
  validateOrder
} from './live/logic'
import type { LiveOrderInput, TradingMode, ValidateField } from './live/logic'

const ui = useUiStore()
const auto = ref(true)
const submitting = ref(false)
const resultHtml = ref('')

function useLiveRead(path: string) {
  const section = useSectionRead<any>()
  const reload = () => section.load(path, signal => apiGet(path, null, signal))
  return { ...section, reload }
}

const { data: gateData, loading: gateLoading, error: gateError, updated: gateTime, reload: loadGate, clear: clearGate } = useLiveRead(EP.strategyLiveGate)
const { data: modeStatus, loading: modeLoading, error: modeError, updated: modeTime, reload: loadMode, clear: clearMode } = useLiveRead(EP.strategyLiveMode)
const { data: account, loading: accountLoading, error: accountError, updated: accountTime, reload: loadAccount } = useLiveRead(EP.strategyLiveAccount)
const refreshing = computed(() => gateLoading.value || accountLoading.value || modeLoading.value)
const modeBusy = ref(false)
const modeActor = ref('web')
const modeConfirm = ref('')
const modeViewState = computed(() => modeView(modeStatus.value))

const wide = window.matchMedia?.('(min-width: 901px)').matches ?? true
const form = reactive<LiveOrderInput>({
  instId: '',
  side: 'buy',
  sz: '1',
  ordType: 'market',
  px: '',
  tdMode: 'isolated',
  reduceOnly: false,
  confirm: ''
})

const instBox = ref<HTMLElement | null>(null)
const szInput = ref<HTMLInputElement | null>(null)
const pxInput = ref<HTMLInputElement | null>(null)

const blockers = computed<string[]>(() => Array.isArray(gateData.value?.blockers) ? gateData.value.blockers : [])
const gatePending = computed(() => {
  const g = gateData.value
  const m = modeStatus.value
  if (gateLoading.value || gateError.value || modeLoading.value || modeError.value || modeBusy.value) return true
  if (!isTradingMode(g?.mode) || typeof g.liveAllowed !== 'boolean' || m?.persistError) return true
  if (m?.effective !== g.mode || typeof m.tradingEnabled !== 'boolean') return true
  return g.liveAllowed && (g.mode === 'SHADOW' || !m.tradingEnabled || !Array.isArray(g.blockers) ||
    blockers.value.length > 0 || checks.value.some(row => row.level === 'BLOCK'))
})
const metrics = computed(() => {
  const mode = modeError.value ? null : modeStatus.value?.effective
  const enabled = modeError.value ? null : modeStatus.value?.tradingEnabled
  const allowed = gatePending.value ? null : gateData.value?.liveAllowed
  return [
    { label: '生效模式', value: isTradingMode(mode) ? mode : '待核实', tone: mode === 'REAL' ? 'warn' : 'info' },
    { label: '交易总开关', value: enabled === true ? '开启' : enabled === false ? '关闭' : '待核实' },
    { label: '门禁结论', value: allowed === true ? '放行 ALLOW' : allowed === false ? '阻断 BLOCK' : '待核实',
      tone: allowed === true ? 'good' : allowed === false ? 'bad' : 'warn' },
    { label: '阻断原因', value: Array.isArray(gateData.value?.blockers) ? blockers.value.length + ' 项' : '待核实', tone: blockers.value.length ? 'bad' : 'info', action: 'checks', hint: '查看检查明细' }
  ]
})

const checks = computed(() => liveChecks(gateData.value))
const checkPanel = ref<HTMLElement | null>(null)

function showChecks() {
  const first = checkPanel.value?.querySelector('details')
  if (first) {
    first.open = true
    first.querySelector('summary')?.focus()
  }
  checkPanel.value?.scrollIntoView?.({ block: 'nearest' })
}
const checksMeta = computed(() => liveChecksMeta(checks.value))
const capEntries = computed(() => liveCapEntries(gateData.value ? gateData.value.caps : null))

const acct = computed(() => liveAccountModel(account.value))
const balance = computed<any[]>(() => {
  const a = account.value
  return a && Array.isArray(a.balance) ? a.balance : []
})
const positions = computed<any[]>(() => {
  const a = account.value
  return a && Array.isArray(a.positions) ? a.positions : []
})
const balanceCols = computed<Col[]>(() => liveDynamicCols(balance.value))
const positionCols = computed<Col[]>(() => liveDynamicCols(positions.value))

function errText(err: any): string {
  return err && err.message ? String(err.message) : String(err)
}


const modeLocked = computed(() => modeBusy.value || submitting.value || modeLoading.value || !!modeError.value ||
  !isTradingMode(modeStatus.value?.effective))

async function changeMode(target?: TradingMode) {
  if (modeLocked.value) return
  const view = modeViewState.value
  if (target) {
    const bad = modeSwitchError(target, modeConfirm.value)
    if (bad) {
      ui.toast(bad, 'err')
      return
    }
  } else if (!view.hasOverride || !isTradingMode(view.configured)) return
  const actor = modeActor.value || 'web'
  const token = modeConfirm.value
  modeBusy.value = true
  try {
    const ok = target
      ? await ui.confirmDialog('确认切换交易模式到 ' + target + '？', modeConfirmHtml(target, view), '切到 ' + target)
      : await ui.confirmDialog('确认恢复 yml 默认模式？',
          '<div class="live-confirm-list">删除页面覆盖值，回到 yml 的 <strong>' + esc(view.configured) +
          '</strong>（当前生效 ' + esc(view.effective) + '）</div>', '恢复默认')
    if (!ok) return
    if (modeError.value || modeLoading.value || modeViewState.value !== view) {
      ui.toast('模式状态已更新，请重新确认', 'info')
      return
    }
    const data = target
      ? await apiPost(EP.strategyLiveMode, modeSwitchBody(target, actor, token))
      : await apiPost(EP.strategyLiveModeReset + '?actor=' + encodeURIComponent(actor))
    // 切换前发起的轮询不能覆盖写入结果。
    clearMode()
    clearGate()
    modeStatus.value = data
    modeTime.value = Date.now()
    modeConfirm.value = ''
    if (target === 'REAL' && data?.tradingEnabled === false) {
      ui.toast('已切到 REAL，但总开关 trading.enabled=false，门禁仍会 BLOCK', 'info')
    } else if (data?.effective === (target ?? view.configured)) {
      ui.toast(target ? '交易模式已切到 ' + target : '已恢复 yml 默认模式 ' + view.configured, 'ok')
    } else {
      ui.toast('模式写入结果待核实，请刷新', 'info')
    }
    void loadGate()
  } catch (err: any) {
    modeError.value = '模式写入结果不明，请重新读取。'
    ui.toast((target ? '切换失败：' : '恢复默认失败：') + errText(err), 'err')
  } finally {
    modeBusy.value = false
  }
}

async function loadAll(manual: boolean): Promise<void> {
  const results = await Promise.all([loadGate(), loadAccount(), loadMode()])
  if (manual) {
    if (results.every(Boolean)) ui.toast('门禁数据已刷新', 'ok')
    else ui.toast('刷新完成，但有接口失败', 'err')
  }
}

function refreshNow(): void {
  void loadAll(true)
}

function focusField(field: ValidateField): void {
  if (field === 'instId') {
    const el = instBox.value ? (instBox.value.querySelector('input,textarea') as HTMLElement | null) : null
    if (el) el.focus()
  } else if (field === 'sz') {
    if (szInput.value) szInput.value.focus()
  } else if (pxInput.value) {
    pxInput.value.focus()
  }
}

async function submitOrder(): Promise<void> {
  if (submitting.value || gatePending.value) return
  const input: LiveOrderInput = {
    instId: form.instId,
    side: form.side,
    sz: form.sz,
    ordType: form.ordType,
    px: form.px,
    tdMode: form.tdMode,
    reduceOnly: form.reduceOnly,
    confirm: form.confirm
  }
  const v = validateOrder(input)
  if (!v.ok) {
    ui.toast(v.msg, 'err')
    focusField(v.field)
    return
  }
  const g = gateData.value
  submitting.value = true
  try {
    const ok = await ui.confirmDialog('确认提交下单请求？', confirmBodyHtml(input, g.liveAllowed, g.mode), '确认提交')
    if (!ok) return
    if (gatePending.value || gateData.value !== g) {
      ui.toast('门禁状态已更新，请重新核对后提交', 'info')
      return
    }
    const res = await apiPost<any>(EP.strategyLiveOrders, buildOrderBody(input))
    resultHtml.value = orderResultHtml(res || {})
    ui.toast('下单请求已被接受', 'ok')
    clearGate()
    void loadGate()
  } catch (err: any) {
    gateError.value = '请重新读取门禁并核对订单执行结果。'
    resultHtml.value = orderErrorHtml(err)
    if (err && err.status === 422) ui.toast('被门禁拦截（符合预期）：HTTP 422', 'info')
    else ui.toast('下单失败：' + errText(err), 'err')
  } finally {
    submitting.value = false
  }
}

const polling = usePolling(() => loadAll(false), LIVE_POLL_MS, { enabled: auto, immediate: false })
watch(auto, () => polling.restart())

onMounted(() => {
  void loadAll(false)
})
</script>

<template>
  <section class="page" data-page="live">
    <div class="page-head">
      <div>
        <h1>实盘门禁</h1>
        <p class="muted">
          查看最近一次门禁评估和交易模式。提交订单时，服务端会重新检查门禁。
        </p>
      </div>
      <div class="page-actions">
        <label class="switch"><input v-model="auto" type="checkbox" /><span>每 10 秒自动刷新</span></label>
        <button class="btn btn-sm" type="button" :disabled="refreshing" :aria-busy="refreshing ? 'true' : 'false'" @click="refreshNow">
          刷新
        </button>
      </div>
    </div>


    <section class="card" aria-label="实盘状态">
      <div class="check-values hint">
        <span v-if="gateTime">门禁{{ gateError ? '上次成功' : '更新' }} {{ fmtTime(gateTime) }}</span>
        <span v-if="modeTime">模式{{ modeError ? '上次成功' : '更新' }} {{ fmtTime(modeTime) }}</span>
      </div>
      <div v-if="gateError" class="alert danger">
        门禁待核实，以下明细仅供参考。{{ gateError }}
        <button class="btn btn-sm" type="button" aria-label="重试门禁" :disabled="gateLoading" @click="loadGate">重试门禁</button>
      </div>
      <div v-if="modeError" class="alert danger">
        模式待核实，旧值仅供参考。{{ modeError }}
        <button class="btn btn-sm" type="button" :disabled="modeLoading" @click="loadMode">重试模式</button>
      </div>
      <MetricStrip :items="metrics" @select="showChecks" />
      <div v-if="blockers.length" class="live-blockers-box">
        <div class="live-blockers-title">拦截原因 blockers（{{ blockers.length }} 项）</div>
        <ul class="live-blockers">
          <li v-for="(reason, i) in blockers" :key="i" v-html="liveBlockerHtml(reason)"></li>
        </ul>
      </div>
    </section>

    <div class="gate-layout">
      <section ref="checkPanel" class="card" aria-label="门禁检查明细">
        <div class="card-head">
          <h2>门禁检查明细</h2>
          <span class="muted" v-if="checks.length">{{ checksMeta }}</span>
        </div>
        <StateBlock v-if="gateLoading && !gateData" kind="loading" text="加载中…" />
        <div v-else-if="!checks.length" class="state">暂无检查明细</div>
        <details v-for="row in checks" :key="row.id" class="gate-check">
          <summary>
            <span class="badge" :data-status="row.level">{{ row.label }} {{ row.level }}</span>
            <strong>{{ row.id }}</strong> {{ row.message }}
          </summary>
          <div v-if="row.values" class="check-values">
            <span>实际值 <b>{{ row.values.actual }}</b></span>
            <span>{{ row.values.limitLabel }} <b>{{ row.values.limit }}</b></span>
          </div>
          <pre v-if="row.metric" class="json-out">{{ row.metric }}</pre>
          <p v-else-if="!row.values" class="hint">未返回指标，详见检查说明。</p>
        </details>
      </section>
      <details class="card" :open="wide">
        <summary>风控上限 caps</summary>
        <div v-if="capEntries.length" class="kv-grid live-caps-grid">
          <div v-for="row in capEntries" :key="row[0]" class="kv">
            <span class="kv-key">{{ row[0] }}</span>
            <span class="kv-val">{{ row[1] }}</span>
          </div>
        </div>
        <StateBlock v-else-if="gateLoading && !gateData" kind="loading" text="加载中…" />
        <div v-else class="state">暂无数据（gate 未返回 caps）</div>
      </details>
    </div>

    <div class="card">
      <div class="card-head">
        <h2>交易模式开关</h2>
        <span class="muted">GET/POST /api/v1/strategy/live/mode</span>
      </div>
      <StateBlock v-if="modeLoading && !modeStatus" kind="loading" text="加载中…" />
      <StateBlock v-else-if="modeError && !modeStatus" kind="error" text="模式待核实" retry-text="重试" @retry="loadAll(true)" />
      <div v-else>
        <div class="kv-grid">
          <div class="kv">
            <span class="kv-key">生效模式 effective</span>
            <span class="kv-val">{{ modeViewState.effective }}</span>
          </div>
          <div class="kv">
            <span class="kv-key">yml 默认 configured</span>
            <span class="kv-val">{{ modeViewState.configured }}</span>
          </div>
          <div class="kv">
            <span class="kv-key">页面覆盖 override</span>
            <span class="kv-val">{{ modeViewState.override }}</span>
          </div>
          <div class="kv">
            <span class="kv-key">来源 source</span>
            <span class="kv-val">{{ modeViewState.source }}</span>
          </div>
          <div class="kv">
            <span class="kv-key">总开关 trading.enabled</span>
            <span class="kv-val">{{ modeViewState.enabled ?? '待核实' }}</span>
          </div>
          <div class="kv">
            <span class="kv-key">realReady</span>
            <span class="kv-val">{{ modeViewState.realReady ?? '待核实' }}</span>
          </div>
        </div>
        <p v-if="modeViewState.updated" class="hint">{{ modeViewState.updated }}</p>
        <div v-if="modeViewState.warning" class="alert">{{ modeViewState.warning }}</div>
        <div class="form-grid">
          <div class="field">
            <label for="live-mode-confirm">REAL 确认口令</label>
            <input id="live-mode-confirm" v-model="modeConfirm" type="text" :placeholder="MODE_REAL_CONFIRM" autocomplete="off" />
            <p class="hint">只有切 REAL 才校验，与受控下单的 confirm 同一个口令</p>
          </div>
          <div class="field">
            <label for="live-mode-actor">操作人 actor</label>
            <input id="live-mode-actor" v-model="modeActor" type="text" placeholder="web" autocomplete="off" />
            <p class="hint">写进 okx_runtime_setting.updated_by 审计列</p>
          </div>
        </div>
        <div role="group" aria-label="切换交易模式" class="form-actions">
          <span class="hint">切换立即生效、无需重启，重启后仍保持；总开关 enabled=false 时 REAL 也不会真正下单。</span>
          <div class="check-values">
            <button
              v-for="m in TRADING_MODES"
              :key="m"
              class="btn btn-sm"
              :class="{ 'btn-primary': m === modeViewState.effective }"
              type="button"
              :data-mode="m"
              :disabled="modeLocked || m === modeViewState.effective"
              @click="changeMode(m)"
            >
              {{ m }}
            </button>
          </div>
        </div>
        <div role="group" aria-label="恢复默认" class="form-actions">
          <span class="hint">删除页面覆盖后，恢复默认模式 {{ modeViewState.configured }}。</span>
          <div class="btn-group">
            <button class="btn btn-sm" type="button" :disabled="modeLocked || !modeViewState.hasOverride || !isTradingMode(modeViewState.configured)" @click="changeMode()">
              恢复 yml 默认
            </button>
          </div>
        </div>
      </div>
    </div>



    <div class="card">
      <div class="card-head">
        <h2>交易所账户</h2>
        <span class="muted">GET /api/v1/strategy/live/account</span>
      </div>
      <StateBlock v-if="accountLoading && !account" kind="loading" text="加载中…" />
      <div v-if="accountError" class="alert danger">
        账户待核实。{{ accountError }}
        <button type="button" class="btn btn-sm" :disabled="accountLoading" @click="loadAccount">重试账户</button>
      </div>
      <p v-if="accountTime" class="hint">{{ accountError ? '上次成功' : '账户更新' }} {{ fmtTime(accountTime) }}</p>
      <div v-if="account">
        <div v-if="acct.configured" class="live-account-on">
          已配置 API 密钥（mode={{ acct.mode }}）：余额 {{ fmtInt(acct.balanceCount) }} 条 · 持仓
          {{ fmtInt(acct.positionCount) }} 条，数据来自交易所。
        </div>
        <div v-else class="live-account-off">
          <div class="live-account-off-title">未配置 API 密钥（configured=false）</div>
          <div class="live-account-off-reason">{{ acct.reason }}</div>
          <div class="live-account-off-meta mono">{{ acct.meta }}</div>
        </div>
        <div class="card-head live-account-head">
          <h2>余额 balance</h2>
          <span class="muted">{{ fmtInt(acct.balanceCount) }} 条</span>
        </div>
        <div class="table-wrap">
          <DataTable :cols="balanceCols" :rows="balance" empty-text="暂无数据" />
        </div>
        <div class="card-head live-account-head">
          <h2>持仓 positions</h2>
          <span class="muted">{{ fmtInt(acct.positionCount) }} 条</span>
        </div>
        <div class="table-wrap">
          <DataTable :cols="positionCols" :rows="positions" empty-text="暂无数据" />
        </div>
      </div>
    </div>

    <form class="card" aria-label="受控下单" novalidate @submit.prevent="submitOrder">
      <div class="card-head">
        <h2>受控下单</h2>
        <span class="muted">POST /api/v1/strategy/live/orders（门禁不通过返回 422）</span>
      </div>
      <div class="form-grid">
        <div ref="instBox" class="field">
          <label>instId</label>
          <InstPicker id="live-inst" v-model="form.instId" placeholder="BTC-USDT-SWAP" />
          <p class="hint">SWAP / FUTURES，聚焦展开库内合约</p>
        </div>
        <div class="field">
          <label for="live-side">side</label>
          <select id="live-side" v-model="form.side">
            <option value="buy">buy 买入</option>
            <option value="sell">sell 卖出</option>
          </select>
        </div>
        <div class="field">
          <label for="live-sz">sz 张数</label>
          <input id="live-sz" ref="szInput" v-model="form.sz" type="number" min="1" step="1" placeholder="1" />
          <p class="hint">按合约张数，不是 USD</p>
        </div>
        <div class="field">
          <label for="live-ordtype">ordType</label>
          <select id="live-ordtype" v-model="form.ordType">
            <option value="market">market</option>
            <option value="limit">limit</option>
          </select>
        </div>
        <div class="field">
          <label for="live-px">px 限价</label>
          <input id="live-px" ref="pxInput" v-model="form.px" type="number" min="0" step="any" placeholder="限价单必填" />
        </div>
        <div class="field">
          <label for="live-tdmode">tdMode</label>
          <select id="live-tdmode" v-model="form.tdMode">
            <option value="isolated">isolated 逐仓</option>
            <option value="cross">cross 全仓</option>
          </select>
        </div>
        <div class="field">
          <label for="live-confirm">confirm 二次确认口令</label>
          <input id="live-confirm" v-model="form.confirm" type="text" placeholder="REAL 模式填 CONFIRM-REAL-TRADING" autocomplete="off" />
          <p class="hint">只有 mode=REAL 才校验</p>
        </div>
        <div class="field">
          <label>reduceOnly</label>
          <label class="check inline"><input v-model="form.reduceOnly" type="checkbox" /><span>只减仓</span></label>
        </div>
      </div>
      <div class="form-actions">
        <span class="hint" v-if="gatePending">门禁待核实，请刷新后再提交。</span>
        <span class="hint" v-else>{{ gateData.mode }} · {{ gateData.liveAllowed ? '放行' : '阻断' }}，提交前请核对模式、方向和张数。</span>
        <div class="btn-group">
          <button class="btn btn-primary" type="submit" :disabled="submitting || gatePending" :aria-busy="submitting ? 'true' : 'false'">
            提交下单
          </button>
        </div>
      </div>
      <div class="result-slot" v-html="resultHtml"></div>
    </form>
  </section>
</template>

<style scoped>
.gate-layout { display: grid; grid-template-columns: minmax(0, 2fr) minmax(0, 1fr); gap: var(--space-5); align-items: start; }
.gate-layout > .card { margin: 0; }
.card { min-width: 0; overflow-wrap: anywhere; }
.gate-check { border-top: 1px solid var(--border); }
summary { padding: var(--space-4) 0; cursor: pointer; }
.gate-check strong { margin: 0 var(--space-3); }
.check-values { display: flex; flex-wrap: wrap; gap: var(--space-5); margin-bottom: var(--space-3); }
.json-out { white-space: pre-wrap; }
@media (max-width: 900px) {
  .gate-layout, .form-grid, .kv-grid { grid-template-columns: minmax(0, 1fr); }
  .card-head, .form-actions { flex-wrap: wrap; }
}
</style>
