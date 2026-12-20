<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { fmtInt, fmtTime } from '../lib/format'
import HealthOverview from './health/HealthOverview.vue'
import { freshness } from './health/overview'
import { useHealthData } from './health/useHealthData'
import { useUiStore } from '../stores/ui'
import { usePolling } from '../composables/usePolling'
import DataTable from '../components/DataTable.vue'
import StateBlock from '../components/StateBlock.vue'
import {
  HEALTH_LEVELS,
  HEALTH_PAGE_LIMIT,
  healthChecksCols,
  healthCheckedAt,
  healthListMeta,
  healthSummaryHtml,
  healthSummaryMeta,
  queryOfHash,
  summarizeHealth
} from './health/logic'
import {
  V3_POLL_MS,
  accuracyCols,
  botCols,
  coinCols,
  profileSummary,
  ruleCols,
  ruleMetaHtml,
  survivalText,
  systemSummary,
  verdictCols,
  type ObjectView
} from './health/v3'

const ui = useUiStore()
const auto = ref(true)
const refreshing = ref(false)
const checking = ref(false)
const active = ref('overview')
const TABS = [
  { name: 'overview', label: '风险总览', title: '当前风险、数据缺口和历史告警' },
  { name: 'coins', label: '按币', title: '按币：波动/流动性定阈值的逐币检查' },
  { name: 'bots', label: '按机器人', title: '按机器人：马丁层位、强平投影与状态机' },
  { name: 'system', label: '组合与系统', title: '组合层敞口/回撤与系统层数据健康' },
  { name: 'verdicts', label: '判定流水', title: '每条结论及其 1h/4h/24h 事后兑现' },
  { name: 'accuracy', label: '规则分析', title: '24 小时命中率与样本构成' },
  { name: 'checks', label: '原始明细', title: '旧口径九类规则的历史明细' }
]

const { sources, failures, load, loadTab, checksInfoText, coinPick, botPick, verdictRule, level, offset, days } = useHealthData(active)
const rules = sources.rules.data
const { data: coins, loading: coinsLoading } = sources.coins
const { data: bots, loading: botsLoading } = sources.bots
const { data: system, loading: systemLoading } = sources.system
const { data: verdicts, loading: verdictsLoading } = sources.verdicts
const { data: accuracy, loading: accuracyLoading } = sources.accuracy
const { data: latestRows, loading: latestLoading } = sources.latest
const { data: checks, loading: checksLoading } = sources.checks
const systemUpdated = sources.system.updated
const coinsUpdated = sources.coins.updated
const botsUpdated = sources.bots.updated
// 仅推进本地显示时钟；关闭网络轮询或刷新失败时，旧判定仍会自然过期。
const tick = ref(Date.now())
usePolling(() => { tick.value = Date.now() }, 5000, { immediate: false })
const timedSystem = computed(() => {
  const data = system.value
  if (!data?.serverTimeMs || !systemUpdated.value) return data
  const elapsed = Math.max(0, tick.value - systemUpdated.value)
  return { ...data, serverTimeMs: data.serverTimeMs + elapsed }
})
const checked = computed(() => {
  const snapshot = timedSystem.value
  if (!snapshot?.lastRunAtMs) return systemUpdated.value ? '体检时间待核实' : ''
  const state = freshness(snapshot.lastRunAtMs, snapshot)
  return `最近体检 ${fmtTime(snapshot.lastRunAtMs)} · ${state}`
})

const coinTableCols = coinCols()
const botTableCols = botCols()
const ruleTableCols = ruleCols()
const verdictTableCols = verdictCols()
const accuracyTableCols = accuracyCols()
const checkCols = healthChecksCols()

const knownRuleIds = computed(() => rules.value.map((r) => r.id))
const summary = computed(() => summarizeHealth(latestRows.value, knownRuleIds.value))
const summaryHtml = computed(() => healthSummaryHtml(summary.value))
const summaryMeta = computed(() => healthSummaryMeta(summary.value))
const checkedAt = computed(() => healthCheckedAt(summary.value))
const listMeta = computed(() => healthListMeta(level.value))
const prevDisabled = computed(() => offset.value <= 0)
const nextDisabled = computed(() => checks.value.length < HEALTH_PAGE_LIMIT)

const pickedCoin = computed<ObjectView | null>(() => {
  const list = coins.value
  for (let i = 0; i < list.length; i++) if (list[i].objectId === coinPick.value) return list[i]
  return list.length ? list[0] : null
})
const pickedBot = computed<ObjectView | null>(() => {
  const list = bots.value
  for (let i = 0; i < list.length; i++) if (list[i].objectId === botPick.value) return list[i]
  return list.length ? list[0] : null
})

function errText(err: any): string {
  return err && err.message ? String(err.message) : String(err)
}

async function loadActive(manual: boolean) {
  if (!manual) { await loadTab(); return }
  if (refreshing.value) return
  refreshing.value = true
  try {
    await Promise.all([loadTab(), load('rules')])
    if (failures.value.length) ui.toast('部分数据刷新失败', 'err')
    else ui.toast('健康度已刷新', 'ok')
  } finally { refreshing.value = false }
}

function refreshNow() { void loadActive(true) }
function switchTab(name: string) {
  if (name === active.value) return
  active.value = name
  void loadTab()
}
function onLevelChange() { offset.value = 0; void load('checks') }
function onRuleChange() { void load('verdicts') }
function prevPage() { offset.value = Math.max(0, offset.value - HEALTH_PAGE_LIMIT); void load('checks') }
function nextPage() { offset.value += HEALTH_PAGE_LIMIT; void load('checks') }

/* 人工静音：这套设计里唯一由人直接压住判定的通道。
 * 静音只压到 WATCH，且必须带过期时间——永久静音等于把这条规则删掉。 */
async function muteObject(kind: string, id: string, hours: number): Promise<void> {
  try {
    const r = await apiPost<any>(EP.strategyHealthPin, null, {
      objectKind: kind,
      objectId: id,
      hours,
      by: 'ui'
    })
    ui.toast('已静音 ' + hours + ' 小时（命中 ' + fmtInt(r?.pinned) + ' 条规则）', 'ok')
    await loadActive(false)
  } catch (err: any) {
    ui.toast('静音失败：' + errText(err), 'err')
  }
}

async function unmuteObject(kind: string, id: string): Promise<void> {
  try {
    const r = await apiPost<any>(EP.strategyHealthUnpin, null, { objectKind: kind, objectId: id })
    ui.toast('已取消静音（清除 ' + fmtInt(r?.cleared) + ' 条）', 'ok')
    await loadActive(false)
  } catch (err: any) {
    ui.toast('取消静音失败：' + errText(err), 'err')
  }
}

/* 手动跑一轮 V3 体检：这是唯一会写库的动作，按钮要防重入 */
async function runCheck(): Promise<void> {
  if (checking.value) return
  checking.value = true
  try {
    const r = await apiPost<any>(EP.strategyHealthRun)
    const res = r || {}
    const text =
      res.summary ||
      '币 ' + fmtInt(res.coins) + ' · 机器人 ' + fmtInt(res.bots) + ' · 结论 ' + fmtInt(res.rules)
    ui.toast('体检完成：' + text + '，耗时 ' + fmtInt(res.durationMs) + ' ms', 'ok')
    await loadActive(false)
  } catch (err: any) {
    ui.toast('体检失败：' + errText(err), 'err')
  } finally {
    checking.value = false
  }
}

/* 旧口径跑一轮（保留兼容）：仍走 /health/check */
async function runLegacyCheck(): Promise<void> {
  if (checking.value) return
  checking.value = true
  try {
    const r = await apiPost<any>(EP.strategyHealthCheck)
    const res = r || {}
    const text =
      res.summary || 'ok=' + fmtInt(res.ok) + ' warn=' + fmtInt(res.warn) + ' fail=' + fmtInt(res.fail)
    ui.toast('体检完成：' + text + '，耗时 ' + fmtInt(res.durationMs) + ' ms', 'ok')
    offset.value = 0
    await Promise.all([load('latest'), load('checks')])
  } catch (err: any) {
    ui.toast('体检失败：' + errText(err), 'err')
  } finally {
    checking.value = false
  }
}

const polling = usePolling(() => loadActive(false), V3_POLL_MS, { enabled: auto, immediate: false })
watch(auto, () => polling.restart())

/* 深链：我的订单 → 运行中，点健康度徽标会带 ?tab=coins|bots&object=<id> 过来。
 * 落到对应 tab 并选中该对象。只在首屏应用一次：之后用户切 tab 不该被 URL 拽回去。 */
function applyRoutePick() {
  const q = queryOfHash(window.location.hash)
  const tab = q.tab || (q.object ? 'coins' : 'overview')
  if (TABS.some(t => t.name === tab)) active.value = tab
  if (tab === 'bots') botPick.value = q.object || ''
  if (tab === 'coins') coinPick.value = q.object || ''
}

onMounted(() => {
  applyRoutePick()
  void load('rules')
  void loadTab()
})
</script>

<template>
  <section class="page" data-page="health">
    <div class="page-head">
      <div>
        <h1>健康度</h1>
        <p class="muted">按对象查看风险和判定依据。刷新只读取数据，跑一轮体检会写入新判定。</p>
      </div>
      <div class="page-actions">
        <span class="hint">{{ active === 'checks' ? checkedAt : checked }}</span>
        <label class="switch"><input v-model="auto" type="checkbox" /><span>每 20 秒自动刷新</span></label>
        <button class="btn btn-sm" type="button" :disabled="refreshing" :aria-busy="refreshing ? 'true' : 'false'" @click="refreshNow">
          刷新数据
        </button>
        <button class="btn btn-sm btn-primary" type="button" :disabled="checking" :aria-busy="checking ? 'true' : 'false'" @click="runCheck">
          跑一轮体检
        </button>
      </div>
    </div>

    <div v-for="failure in failures" :key="failure.name" :data-error="failure.name" class="alert danger" role="alert">
      {{ failure.title }}{{ failure.updated ? '刷新失败，上次成功 ' + fmtTime(failure.updated) : '不可用' }} · {{ failure.error }}
      <span v-if="failure.name === 'rules' && !failure.updated">（按规则编号显示）</span>
      <button class="btn btn-sm" :disabled="failure.busy" @click="load(failure.name)">重试</button>
    </div>

    <div class="tabs" role="tablist">
      <button
        v-for="t in TABS"
        :key="t.name"
        class="tab"
        :class="{ 'is-active': active === t.name }"
        type="button"
        role="tab"
        :aria-selected="active === t.name ? 'true' : 'false'"
        @click="switchTab(t.name)"
      >
        {{ t.label }}
      </button>
    </div>

    <HealthOverview v-show="active === 'overview'" :visible="active === 'overview'"
      :coins="coins" :bots="bots" :system="timedSystem" :rules="rules"
      :received="{ coins: coinsUpdated, bots: botsUpdated, system: systemUpdated }"
      :busy="{ coins: coinsLoading, bots: botsLoading, system: systemLoading }" />

    <!-- 按币 -->
    <div v-show="active === 'coins'" class="card">
      <div class="card-head">
        <h2>按币</h2>
        <span class="muted">阈值来自该币自身 30 天样本；样本不足会标注并降级</span>
      </div>
      <div class="table-wrap">
        <StateBlock v-if="coinsLoading && !coins.length" kind="loading" text="加载中…" />
        <StateBlock v-else-if="sources.coins.error.value && !coins.length" kind="error" text="暂无可用数据，请重试" />
        <DataTable v-else :cols="coinTableCols" :rows="coins" empty-text="还没有任何币的画像与结论" />
      </div>
      <div v-if="pickedCoin" class="health-detail">
        <div class="health-detail-head">
          <h3 class="mono">{{ pickedCoin.objectId }}</h3>
          <select v-model="coinPick" class="health-pick">
            <option v-for="c in coins" :key="c.objectId" :value="c.objectId">{{ c.objectId }}</option>
          </select>
          <button class="btn btn-sm" type="button" @click="muteObject('COIN', pickedCoin.objectId, 24)">
            静音 24h
          </button>
          <button class="btn btn-sm" type="button" @click="unmuteObject('COIN', pickedCoin.objectId)">
            取消静音
          </button>
        </div>
        <p class="muted">{{ profileSummary(pickedCoin.profile) }}</p>
        <p v-if="pickedCoin.note" class="muted">{{ pickedCoin.note }}</p>
        <div class="table-wrap">
          <DataTable :cols="ruleTableCols" :rows="pickedCoin.rules" empty-text="该币本轮没有任何规则产出（应由对象清单自检兜底）" />
        </div>
      </div>
    </div>

    <!-- 按机器人 -->
    <div v-show="active === 'bots'" class="card">
      <div class="card-head">
        <h2>按机器人</h2>
        <span class="muted">马丁的风险在「继续加仓」：强平价随成交推进而移动，这里按逐层推进投影</span>
      </div>
      <div class="table-wrap">
        <StateBlock v-if="botsLoading && !bots.length" kind="loading" text="加载中…" />
        <StateBlock v-else-if="sources.bots.error.value && !bots.length" kind="error" text="暂无可用数据，请重试" />
        <DataTable v-else :cols="botTableCols" :rows="bots" empty-text="本地还没有登记的马丁机器人" />
      </div>
      <div v-if="pickedBot" class="health-detail">
        <div class="health-detail-head">
          <h3 class="mono">{{ pickedBot.objectId }}</h3>
          <select v-model="botPick" class="health-pick">
            <option v-for="b in bots" :key="b.objectId" :value="b.objectId">{{ b.objectId }}</option>
          </select>
          <button class="btn btn-sm" type="button" @click="muteObject('BOT', pickedBot.objectId, 24)">
            静音 24h
          </button>
          <button class="btn btn-sm" type="button" @click="unmuteObject('BOT', pickedBot.objectId)">
            取消静音
          </button>
        </div>
        <p class="muted">{{ survivalText(pickedBot.rules) }}</p>
        <p v-if="pickedBot.note" class="muted">{{ pickedBot.note }}</p>
        <div class="table-wrap">
          <DataTable :cols="ruleTableCols" :rows="pickedBot.rules" empty-text="该机器人本轮没有任何规则产出" />
        </div>
      </div>
    </div>

    <!-- 组合与系统 -->
    <div v-show="active === 'system'" class="card">
      <div class="card-head">
        <h2>组合与系统</h2>
        <span class="muted">{{ systemSummary(system) }}</span>
      </div>
      <StateBlock v-if="systemLoading && !system" kind="loading" text="加载中…" />
      <StateBlock v-else-if="sources.system.error.value && !system" kind="error" text="暂无可用数据，请重试" />
      <div v-else-if="system?.objects?.length" class="system-detail">
        <section v-for="obj in system.objects" :key="obj.objectKind + obj.objectId">
          <h3 class="health-subhead">{{ obj.objectKind === 'SYSTEM' ? '系统' : '组合' }} · {{ obj.objectId }}</h3>
          <div class="table-wrap"><DataTable :cols="ruleTableCols" :rows="obj.rules" empty-text="本轮无结论" /></div>
        </section>
      </div>
      <template v-else-if="system">
        <h3 class="health-subhead">组合层（敞口 / 集中度 / 回撤）</h3>
        <div class="table-wrap">
          <DataTable :cols="ruleTableCols" :rows="system.portfolio?.rules || []" empty-text="组合层本轮无结论" />
        </div>
        <h3 class="health-subhead">系统层（行情新鲜度 / 接口错误率 / 调度）</h3>
        <div class="table-wrap">
          <DataTable :cols="ruleTableCols" :rows="system.system?.rules || []" empty-text="系统层本轮无结论" />
        </div>
      </template>
    </div>

    <!-- 判定流水 -->
    <div v-show="active === 'verdicts'" class="card">
      <div class="card-head">
        <h2>判定流水</h2>
        <div class="page-actions">
          <label class="hint" for="health-rule">规则</label>
          <select id="health-rule" v-model="verdictRule" class="health-pick" @change="onRuleChange">
            <option value="">全部</option>
            <option v-for="r in rules" :key="r.id" :value="r.id">{{ r.id }}</option>
          </select>
          <span class="muted">最近 200 条 · 事后兑现列由回填任务写入</span>
        </div>
      </div>
      <div class="table-wrap">
        <StateBlock v-if="verdictsLoading && !verdicts.length" kind="loading" text="加载中…" />
        <StateBlock v-else-if="sources.verdicts.error.value && !verdicts.length" kind="error" text="暂无可用数据，请重试" />
        <DataTable v-else :cols="verdictTableCols" :rows="verdicts" empty-text="还没有判定流水" />
      </div>
    </div>

    <!-- 规则准确率 -->
    <div v-show="active === 'accuracy'" class="card">
      <div class="card-head">
        <h2>24 小时命中率</h2>
        <label>判定窗口 <select id="accuracy-days" v-model.number="days" @change="load('accuracy')">
          <option :value="30">近 30 天</option><option :value="7">近 7 天</option>
        </select></label>
        <span class="muted">按判定记录计算：命中 ÷（命中 + 未命中）。排除未知、不适用及待回填；不代表收益率。</span>
      </div>
      <div class="table-wrap">
        <StateBlock v-if="accuracyLoading && !accuracy.length" kind="loading" text="加载中…" />
        <StateBlock v-else-if="sources.accuracy.error.value && !accuracy.length" kind="error" text="暂无可用数据，请重试" />
        <DataTable v-else :cols="accuracyTableCols" :rows="accuracy" empty-text="还没有任何规则跑满 24h 兑现窗口" />
      </div>
    </div>

    <!-- 原始明细（旧口径） -->
    <div v-show="active === 'checks'" class="card">
      <div class="card-head">
        <h2>最近一轮旧口径体检</h2>
        <div class="page-actions">
          <span class="muted">{{ summaryMeta }}</span>
          <button class="btn btn-sm" type="button" :disabled="checking" @click="runLegacyCheck">跑一轮旧口径</button>
        </div>
      </div>
      <StateBlock v-if="latestLoading && !latestRows.length" kind="loading" text="加载中…" />
      <StateBlock v-else-if="sources.latest.error.value && !latestRows.length" kind="error" text="暂无可用数据，请重试" />
      <div v-else-if="summary" v-html="summaryHtml"></div>
      <StateBlock v-else kind="empty" text="暂无体检记录" />
    </div>

    <div v-show="active === 'checks'" class="card">
      <div class="card-head">
        <h2>体检明细</h2>
        <div class="page-actions">
          <label class="hint" for="health-level">level</label>
          <select id="health-level" v-model="level" class="health-level" @change="onLevelChange">
            <option value="">全部</option>
            <option v-for="lv in HEALTH_LEVELS" :key="lv" :value="lv">{{ lv }}</option>
          </select>
          <span class="muted">{{ listMeta }}</span>
        </div>
      </div>
      <div class="table-wrap">
        <StateBlock v-if="checksLoading && !checks.length" kind="loading" text="加载中…" />
        <StateBlock v-else-if="sources.checks.error.value && !checks.length" kind="error" text="暂无可用数据，请重试" />
        <DataTable v-else :cols="checkCols" :rows="checks" empty-text="暂无数据" />
      </div>
      <div class="pager">
        <button class="btn btn-sm" type="button" :disabled="prevDisabled" @click="prevPage">上一页</button>
        <span class="pager-info">{{ checksInfoText }}</span>
        <button class="btn btn-sm" type="button" :disabled="nextDisabled" @click="nextPage">下一页</button>
      </div>
    </div>

    <div class="card">
      <div class="card-head">
        <h2>规则口径</h2>
        <span class="muted">规则名与级别都来自后端 /health/rules，页面不再抄一份清单</span>
      </div>
      <div class="health-rules" v-html="ruleMetaHtml(rules)"></div>
    </div>
  </section>
</template>
