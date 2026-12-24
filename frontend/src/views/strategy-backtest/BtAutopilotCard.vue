<script setup lang="ts">
/* 自动寻优卡片：每天 / 每 N 天自动「回测寻优 → 提升候选 → 影子开仓 →（可选）创建 OKX 合约马丁机器人」。
   配置存 okx_autopilot_config（后端 AutopilotService），这里只做表单与状态展示。 */
import { computed, onMounted, onUnmounted, watch } from 'vue'
import {
  AP_BARS, AP_INTERVALS, AP_LIMITS, AP_ORDER_TYPES, AP_PRESETS, apDetailLines, apEstimateLabel, apFmtLocal, apIntervalLabel, apNextRunLabel, apOrderDesc, apOrderFlags, apPresetLabel, apRealGate, apRunStatusLabel, apSummary, type ApOrderType, apRunBadge, apProgressText, apDurationText } from './autopilotLogic'
import { apPageSession, AP_POLL_MS } from './autopilotSession'

const session = apPageSession()
const { state, dirty, active } = session

const cfg = computed(() => state.config)
const trading = computed(() => (state.status ? state.status.trading : null))
const realGate = computed(() => apRealGate(trading.value))
/* 选真实单是否可行只看门禁：不能用「配置里已经是真实单」兜底，否则选了 REAL 却看不到不可用原因 */
const realAllowed = computed(() => realGate.value.allowed)
const nextLabel = computed(() => apNextRunLabel(state.status, Date.now()))
const lastRun = computed(() => (state.status ? state.status.lastRun : null))
const lastLines = computed(() => apDetailLines(lastRun.value))
const statusText = computed(() => apSummary(lastRun.value))
/* 单批回测耗时预估：按 2026-11-19 生产机 2 线程 1m 实测线性标定（见 autopilotLogic 顶部注释） */
const estimateLabel = computed(() => apEstimateLabel(cfg.value))

/* 开单类型下拉：改类型时同步两个开关（后端以 orderType 为准，这里同步只为状态自洽） */
const orderType = computed<ApOrderType>({
  get: () => cfg.value.orderType,
  set: (value: ApOrderType) => {
    cfg.value.orderType = value
    const flags = apOrderFlags(value)
    cfg.value.autoShadow = flags.autoShadow
    cfg.value.autoReal = flags.autoReal
  }
})
const orderDesc = computed(() => apOrderDesc(orderType.value))
const wantsReal = computed(() => apOrderFlags(orderType.value).autoReal)
/* 预设说明：与下拉同源，避免模板里再写一遍文案 */
const presetNote = computed(() => {
  const hit = AP_PRESETS.find((p) => p.key === cfg.value.preset)
  return hit ? hit.note : ''
})

const updatedLabel = computed(() => {
  const at = cfg.value.updatedAt
  if (!at) return ''
  const ms = Date.parse(at)
  return Number.isFinite(ms) ? '上次保存 ' + apFmtLocal(ms) : ''
})

/* 间隔下拉里包含自定义值，避免已存在的 5 天配置被选择框吃掉 */
const intervalOptions = computed(() => {
  const days = Number(cfg.value.intervalDays)
  const list = AP_INTERVALS.slice()
  if (!list.includes(days)) list.push(days)
  return list.sort((a, b) => a - b)
})

function onTradingHint(): string {
  const t = trading.value
  if (!t) return '交易门禁状态未知'
  const used = typeof t.dailyUsedUsd === 'number' ? t.dailyUsedUsd : null
  const cap = typeof t.dailyCapUsd === 'number' ? t.dailyCapUsd : null
  const mode = t.mode || 'UNKNOWN'
  const base = '当前模式 ' + mode + (t.liveAllowed ? '（门禁放行）' : '（门禁未放行）')
  if (used === null || cap === null) return base
  return base + ' · 当日真实名义已用 ' + used.toFixed(2) + ' / ' + cap.toFixed(2) + ' USD'
}

async function onSave(): Promise<void> {
  await session.save()
}

async function onRunNow(): Promise<void> {
  const ok = await session.runNow()
  if (ok) await session.loadRuns(true)
}

/* 有任务在跑时每 5 秒刷新一次状态与记录；跑完自动停表 */
let timer: ReturnType<typeof setInterval> | null = null

function stopPolling(): void {
  if (timer !== null) {
    clearInterval(timer)
    timer = null
  }
}

function startPolling(): void {
  if (timer !== null) return
  timer = setInterval(function () {
    void session.load(true)
    void session.loadRuns(true)
  }, AP_POLL_MS)
}

watch(active, function (running: boolean) {
  if (running) startPolling()
  else stopPolling()
})

onMounted(function () {
  void session.load()
  void session.loadRuns()
})

onUnmounted(stopPolling)
</script>

<template>
  <section class="card ap-card">
    <div class="card-head">
      <h2>自动寻优（每天 / 每 N 天）</h2>
      <span class="muted">GET/POST /api/v1/strategy/autopilot</span>
    </div>
    <p class="hint">
      开启后按排期自动执行：全量回测寻优 → 挑最优 CANDIDATE → 提升为影子策略 → 影子 tick 开仓 →
      （可选）创建 OKX 合约马丁机器人。时区固定 Asia/Shanghai。
    </p>

    <div class="form-grid">
      <div class="field">
        <label class="switch"><input v-model="cfg.enabled" type="checkbox"><span>启用自动寻优</span></label>
        <p class="hint">{{ apIntervalLabel(cfg.intervalDays) }} {{ cfg.runAt }} · {{ nextLabel }}</p>
      </div>
      <div class="field">
        <label for="ap-interval">间隔天数</label>
        <select id="ap-interval" v-model.number="cfg.intervalDays">
          <option v-for="d in intervalOptions" :key="d" :value="d">{{ apIntervalLabel(d) }}</option>
        </select>
        <p class="hint">{{ AP_LIMITS.intervalDaysMin }}~{{ AP_LIMITS.intervalDaysMax }} 天；常用 1 / 2 / 3 / 7</p>
      </div>
      <div class="field">
        <label for="ap-run-at">触发时间（+08:00）</label>
        <input id="ap-run-at" v-model="cfg.runAt" type="time">
        <p class="hint">例：09:30 = 每天 09:30 起跑，落在开盘后、数据校验之后</p>
      </div>
      <div class="field">
        <label for="ap-bar">bar</label>
        <select id="ap-bar" v-model="cfg.bar">
          <option v-for="b in AP_BARS" :key="b" :value="b">{{ b }}</option>
        </select>
        <p class="hint">与手动回测同一口径，默认 1m</p>
      </div>
      <div class="field">
        <label for="ap-coins">coinLimit</label>
        <input id="ap-coins" v-model.number="cfg.coinLimit" type="number" :min="AP_LIMITS.coinLimitMin" :max="AP_LIMITS.coinLimitMax" step="1">
        <p class="hint">每次回测使用前 N 个 live SWAP（上限 {{ AP_LIMITS.coinLimitMax }} = 全市场）</p>
      </div>
      <div class="field">
        <label for="ap-combos">combos</label>
        <input id="ap-combos" v-model.number="cfg.combos" type="number" :min="AP_LIMITS.combosMin" :max="AP_LIMITS.combosMax" step="1">
        <p class="hint">抽样组合数（上限 {{ AP_LIMITS.combosMax }}）；越大越慢</p>
      </div>
      <div class="field">
        <label for="ap-preset">参数范围预设</label>
        <select id="ap-preset" v-model="cfg.preset">
          <option v-for="p in AP_PRESETS" :key="p.key" :value="p.key">{{ p.label }}</option>
        </select>
        <p class="hint">{{ presetNote }}（当前：{{ apPresetLabel(cfg.preset) }}）</p>
      </div>
      <div class="field">
        <label for="ap-real-max">真实单上限（笔/次）</label>
        <input id="ap-real-max" v-model.number="cfg.maxRealOrders" type="number" :min="AP_LIMITS.maxRealOrdersMin" :max="AP_LIMITS.maxRealOrdersMax" step="1">
        <p class="hint">仅对 autoReal 生效，最多下 {{ AP_LIMITS.maxRealOrdersMax }} 笔（金额仍受日名义额上限与已有持仓约束）</p>
      </div>
    </div>

    <p class="hint ap-estimate">本配置单批回测预估耗时：<strong>{{ estimateLabel }}</strong>（{{ cfg.coinLimit }} 币 × {{ cfg.combos }} 组 × {{ cfg.bar }}，90 天窗口，2 线程实测标定）</p>

    <div class="check-group">
      <span class="check-group-title">自动动作</span>
      <div class="check-grid">
        <label class="check"><input v-model="cfg.autoPromote" type="checkbox"><span>自动提升最优候选为策略</span></label>
        <label class="check ap-order"><span>开单类型</span>
          <select id="ap-order-type" v-model="orderType">
            <option v-for="o in AP_ORDER_TYPES" :key="o.value" :value="o.value">{{ o.label }}</option>
          </select>
        </label>
      </div>
      <p class="hint">{{ orderDesc }}</p>
      <p v-if="wantsReal && !realAllowed" class="hint">现在下不了真实单：{{ realGate.reason }}</p>
      <p v-else-if="wantsReal" class="hint">
        真实单逐币创建 OKX 官方合约马丁机器人（contract_dca）：首单保证金 = 平台最小名义 ÷ 杠杆（不低于 2U），
        同名机器人已在跑则跳过；受单日名义上限约束，任一门禁失败整批跳过（fail-closed）。
      </p>
      <p class="hint">{{ onTradingHint() }}</p>
    </div>

    <div class="ap-actions">
      <button class="btn btn-primary" type="button" :disabled="state.saving" @click="onSave">
        {{ state.saving ? '保存中…' : '保存配置' }}
      </button>
      <button class="btn" type="button" :disabled="state.running || active" @click="onRunNow">
        {{ state.running ? '启动中…' : '立即运行一次' }}
      </button>
      <span v-if="dirty" class="hint">有未保存的修改</span>
      <span v-else-if="updatedLabel" class="hint">{{ updatedLabel }}</span>
      <span v-if="state.status && state.status.backtestRunning" class="hint">当前有回测批次在跑，本轮会跳过</span>
    </div>

    <p v-if="state.error" class="alert danger">{{ state.error }}</p>

    <div class="ap-status">
      <div class="ap-line">
        <span class="muted">上次运行</span>
        <span v-if="lastRun" class="badge" :data-status="lastRun.status">{{ apRunStatusLabel(lastRun.status) }}</span>
        <span v-else class="hint">还没有运行记录</span>
        <span class="hint">{{ statusText }}</span>
      </div>
      <p v-if="lastRun && lastRun.note" class="hint">{{ lastRun.note }}</p>
      <ul v-if="lastLines.length" class="ap-detail">
        <li v-for="line in lastLines" :key="line">{{ line }}</li>
      </ul>
      <p v-if="lastRun && lastRun.error" class="alert danger">{{ lastRun.error }}</p>
    </div>

    <div v-if="state.runs.length" class="ap-runs">
      <div class="ap-runs-head">
        <span class="muted">最近 {{ state.runs.length }} 次</span>
        <span v-if="state.runsLoading" class="hint">刷新中…</span>
      </div>
      <div class="table-wrap">
        <table class="table-jobs">
          <thead>
            <tr><th>#</th><th>触发</th><th>状态</th><th>回测</th><th>策略</th><th>影子/真实</th><th>开始</th></tr>
          </thead>
          <tbody>
            <tr v-for="run in state.runs" :key="run.id">
              <td>{{ run.id }}</td>
              <td>{{ run.trigger }}</td>
              <td><span class="badge" :data-status="run.status">{{ apRunBadge(run) }}</span><small v-if="run.status === 'RUNNING' && apProgressText(run)" class="hint"> {{ apProgressText(run) }}</small></td>
              <td>{{ run.backtestRunId ? '#' + run.backtestRunId : '-' }}</td>
              <td>{{ run.strategyId ? '#' + run.strategyId : '-' }}</td>
              <td>{{ run.shadowOpened }} / {{ run.realOpened }}</td>
              <td>{{ run.startedAt ? apFmtLocal(Date.parse(run.startedAt)) : '-' }}<small v-if="run.durationMs" class="hint"> · {{ apDurationText(run.durationMs) }}</small></td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="state.runsError" class="alert danger">{{ state.runsError }}</p>
    </div>
  </section>
</template>

<style scoped>
/* 自动跟单卡片：布局与间距走令牌，外观沿用全局 .card/.chip/.btn */
.ap-card { margin-bottom: var(--space-8); }
.ap-order {
  display: flex;
  align-items: center;
  gap: var(--space-4);
}
.ap-order select { min-width: 150px; }
.ap-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-5);
  margin-top: var(--space-7);
}
.ap-status { margin-top: var(--space-7); }
.ap-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-4);
  font-size: var(--font-size-md);
}
.ap-detail {
  margin: var(--space-3) 0 0;
  padding-left: var(--space-9);
  font-size: var(--font-size-sm-plus);
  color: var(--text-soft);
  line-height: 1.7;
}
.ap-runs { margin-top: var(--space-8); }
.ap-runs-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-4);
  margin-bottom: var(--space-3);
}
</style>

