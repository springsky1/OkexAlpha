<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { fmtInt } from '../lib/format'
import { useUiStore } from '../stores/ui'
import { usePolling } from '../composables/usePolling'
import DataTable from '../components/DataTable.vue'
import StateBlock from '../components/StateBlock.vue'
import {
  HEALTH_LEVELS,
  HEALTH_PAGE_LIMIT,
  healthChecksCols,
  healthChecksInfo,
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
  type ObjectView,
  type RuleMeta
} from './health/v3'

const ui = useUiStore()
const auto = ref(true)
const refreshing = ref(false)
const checking = ref(false)
const error = ref('')

const active = ref('coins')
const TABS = [
  { name: 'coins', label: '按币', title: '按币：波动/流动性定阈值的逐币检查' },
  { name: 'bots', label: '按机器人', title: '按机器人：马丁层位、强平投影与状态机' },
  { name: 'system', label: '组合与系统', title: '组合层敞口/回撤与系统层数据健康' },
  { name: 'verdicts', label: '判定流水', title: '每条结论及其 1h/4h/24h 事后兑现' },
  { name: 'accuracy', label: '规则准确率', title: '每条规则的事后命中率：阈值该调就调' },
  { name: 'checks', label: '原始明细', title: '旧口径九类规则的历史明细' }
]

/* 规则元数据：规则名、级别、动作全部来自后端，前端不再硬编码 */
const rules = ref<RuleMeta[]>([])
const ruleTitles: Record<string, string> = {}

const coins = ref<ObjectView[]>([])
const coinsLoading = ref(true)
const coinsFailed = ref(false)
const coinsError = ref('')
const coinPick = ref('')

const bots = ref<ObjectView[]>([])
const botsLoading = ref(true)
const botsFailed = ref(false)
const botsError = ref('')
const botPick = ref('')

const system = ref<any>(null)
const systemLoading = ref(true)
const systemFailed = ref(false)
const systemError = ref('')

const verdicts = ref<any[]>([])
const verdictsLoading = ref(true)
const verdictsFailed = ref(false)
const verdictsError = ref('')
const verdictRule = ref('')

const accuracy = ref<any[]>([])
const accuracyLoading = ref(true)
const accuracyFailed = ref(false)
const accuracyError = ref('')

/* 旧口径明细 */
const latestRows = ref<any[]>([])
const latestLoading = ref(true)
const latestFailed = ref(false)
const latestError = ref('')
const level = ref('')
const offset = ref(0)
const checks = ref<any[]>([])
const checksLoading = ref(true)
const checksFailed = ref(false)
const checksError = ref('')
const checksInfoText = ref('')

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

async function loadRules(): Promise<void> {
  const data = await apiGet<RuleMeta[]>(EP.strategyHealthRules)
  const list = Array.isArray(data) ? data : []
  rules.value = list
  for (let i = 0; i < list.length; i++) ruleTitles[list[i].id] = list[i].title
}

async function loadCoins(): Promise<void> {
  if (!coins.value.length) coinsLoading.value = true
  try {
    const data = await apiGet<ObjectView[]>(EP.strategyHealthCoins)
    const list = Array.isArray(data) ? data : []
    coins.value = list
    coinsFailed.value = false
    if (!coinPick.value && list.length) coinPick.value = list[0].objectId
  } catch (err: any) {
    coinsFailed.value = true
    coinsError.value = '按币视图加载失败：' + errText(err)
    throw err
  } finally {
    coinsLoading.value = false
  }
}

async function loadBots(): Promise<void> {
  if (!bots.value.length) botsLoading.value = true
  try {
    const data = await apiGet<ObjectView[]>(EP.strategyHealthBots)
    const list = Array.isArray(data) ? data : []
    bots.value = list
    botsFailed.value = false
    if (!botPick.value && list.length) botPick.value = list[0].objectId
  } catch (err: any) {
    botsFailed.value = true
    botsError.value = '按机器人视图加载失败：' + errText(err)
    throw err
  } finally {
    botsLoading.value = false
  }
}

async function loadSystem(): Promise<void> {
  try {
    system.value = await apiGet<any>(EP.strategyHealthSystem)
    systemFailed.value = false
  } catch (err: any) {
    systemFailed.value = true
    systemError.value = '组合/系统视图加载失败：' + errText(err)
    throw err
  } finally {
    systemLoading.value = false
  }
}

async function loadVerdicts(): Promise<void> {
  try {
    const params: Record<string, unknown> = { limit: 200 }
    if (verdictRule.value) params.rule = verdictRule.value
    const data = await apiGet<any[]>(EP.strategyHealthVerdicts, params)
    verdicts.value = Array.isArray(data) ? data : []
    verdictsFailed.value = false
  } catch (err: any) {
    verdictsFailed.value = true
    verdictsError.value = '判定流水加载失败：' + errText(err)
    throw err
  } finally {
    verdictsLoading.value = false
  }
}

async function loadAccuracy(): Promise<void> {
  if (!accuracy.value.length) accuracyLoading.value = true
  try {
    const data = await apiGet<any[]>(EP.strategyHealthAccuracy, { days: 30 })
    accuracy.value = Array.isArray(data) ? data : []
    accuracyFailed.value = false
  } catch (err: any) {
    accuracyFailed.value = true
    accuracyError.value = '规则准确率加载失败：' + errText(err)
    throw err
  } finally {
    accuracyLoading.value = false
  }
}

async function loadLatest(): Promise<void> {
  if (!latestRows.value.length) latestLoading.value = true
  try {
    const data = await apiGet<any[]>(EP.strategyHealthLatest)
    latestRows.value = Array.isArray(data) ? data : []
    latestFailed.value = false
  } catch (err: any) {
    latestFailed.value = true
    latestError.value = '最近体检加载失败：' + errText(err)
    throw err
  } finally {
    latestLoading.value = false
  }
}

async function loadChecks(): Promise<void> {
  checksLoading.value = true
  const params: Record<string, unknown> = { limit: HEALTH_PAGE_LIMIT, offset: offset.value }
  if (level.value) params.level = level.value
  try {
    const data = await apiGet<any[]>(EP.strategyHealthChecks, params)
    const rows = Array.isArray(data) ? data : []
    checks.value = rows
    checksFailed.value = false
    checksInfoText.value = healthChecksInfo(offset.value, rows.length)
    if (offset.value > 0 && rows.length === 0) {
      offset.value = Math.max(0, offset.value - HEALTH_PAGE_LIMIT)
      checksInfoText.value = '已到末页'
    }
  } catch (err: any) {
    checksFailed.value = true
    checksError.value = '体检明细加载失败：' + errText(err)
    checksInfoText.value = '加载失败'
    throw err
  } finally {
    checksLoading.value = false
  }
}

/* 各 tab 只拉自己需要的数据：一次拉全部会在没有机器人时白打接口 */
async function loadActive(manual: boolean): Promise<void> {
  error.value = ''
  if (manual) refreshing.value = true
  const tasks: Promise<unknown>[] = []
  if (active.value === 'coins') tasks.push(loadCoins().catch((e: unknown) => e))
  if (active.value === 'bots') tasks.push(loadBots().catch((e: unknown) => e))
  if (active.value === 'system') tasks.push(loadSystem().catch((e: unknown) => e))
  if (active.value === 'verdicts') tasks.push(loadVerdicts().catch((e: unknown) => e))
  if (active.value === 'accuracy') tasks.push(loadAccuracy().catch((e: unknown) => e))
  if (active.value === 'checks') {
    tasks.push(loadLatest().catch((e: unknown) => e))
    tasks.push(loadChecks().catch((e: unknown) => e))
  }
  const results = await Promise.all(tasks)
  if (manual) refreshing.value = false
  const parts: string[] = []
  for (let i = 0; i < results.length; i++) {
    const v = results[i]
    if (v instanceof Error && v.message) parts.push(v.message)
  }
  const msg = parts.join('；')
  if (msg) error.value = '部分数据加载失败：' + msg
  if (manual) ui.toast(msg ? '刷新完成，但有接口失败' : '健康度已刷新', msg ? 'err' : 'ok')
}

function refreshNow(): void {
  void loadActive(true)
}

function switchTab(name: string): void {
  active.value = name
  void loadActive(false)
}

function onLevelChange(): void {
  offset.value = 0
  void loadChecks().catch((err: any) => ui.toast('明细加载失败：' + errText(err), 'err'))
}

function onRuleChange(): void {
  void loadVerdicts().catch((err: any) => ui.toast('流水加载失败：' + errText(err), 'err'))
}

function prevPage(): void {
  offset.value = Math.max(0, offset.value - HEALTH_PAGE_LIMIT)
  void loadChecks().catch(() => undefined)
}

function nextPage(): void {
  offset.value = offset.value + HEALTH_PAGE_LIMIT
  void loadChecks().catch(() => undefined)
}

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
    await loadLatest().catch(() => undefined)
    await loadChecks().catch(() => undefined)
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
function applyRoutePick(): boolean {
  const hash = typeof window !== 'undefined' && window.location ? String(window.location.hash || '') : ''
  const q = queryOfHash(hash)
  const tab = String(q.tab || '')
  const objectId = String(q.object || '')
  let changed = false
  if (tab === 'bots' || tab === 'coins') {
    if (active.value !== tab) {
      active.value = tab
      changed = true
    }
  }
  if (objectId) {
    if (active.value === 'bots') {
      if (botPick.value !== objectId) {
        botPick.value = objectId
        changed = true
      }
    } else if (coinPick.value !== objectId) {
      coinPick.value = objectId
      changed = true
    }
  }
  return changed
}

onMounted(() => {
  applyRoutePick()
  void loadRules().catch(() => undefined)
  void loadActive(false)
})
</script>

<template>
  <section class="page" data-page="health">
    <div class="page-head">
      <div>
        <h1>健康度</h1>
        <p class="muted">
          所有距离类判断都按该币自身的波动折算：强平还剩 3% 对 BTC 是紧急、对小币是日常。
          这里不合成综合分，只给级别、维度标签与证据；每条结论都会在 1h/4h/24h 之后回填「到底发生了没有」。
        </p>
      </div>
      <div class="page-actions">
        <span class="hint">{{ checkedAt }}</span>
        <label class="switch"><input v-model="auto" type="checkbox" /><span>每 20 秒自动刷新</span></label>
        <button class="btn btn-sm" type="button" :disabled="refreshing" :aria-busy="refreshing ? 'true' : 'false'" @click="refreshNow">
          刷新
        </button>
        <button class="btn btn-sm btn-primary" type="button" :disabled="checking" :aria-busy="checking ? 'true' : 'false'" @click="runCheck">
          跑一轮体检
        </button>
      </div>
    </div>

    <div v-if="error" class="alert danger">{{ error }}</div>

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

    <!-- 按币 -->
    <div v-show="active === 'coins'" class="card">
      <div class="card-head">
        <h2>按币</h2>
        <span class="muted">阈值来自该币自身 30 天样本；样本不足会标注并降级</span>
      </div>
      <div class="table-wrap">
        <StateBlock v-if="coinsLoading && !coins.length" kind="loading" text="加载中…" />
        <StateBlock v-else-if="coinsFailed && !coins.length" kind="error" :text="coinsError" />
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
        <StateBlock v-else-if="botsFailed && !bots.length" kind="error" :text="botsError" />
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
      <StateBlock v-else-if="systemFailed && !system" kind="error" :text="systemError" />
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
        <StateBlock v-else-if="verdictsFailed && !verdicts.length" kind="error" :text="verdictsError" />
        <DataTable v-else :cols="verdictTableCols" :rows="verdicts" empty-text="还没有判定流水" />
      </div>
    </div>

    <!-- 规则准确率 -->
    <div v-show="active === 'accuracy'" class="card">
      <div class="card-head">
        <h2>规则准确率</h2>
        <span class="muted">
          每条规则在 24h 之后回填「到底发生了没有」；命中率低的规则说明阈值偏离，而不是市场太吵。
          分母为 0 时显示「样本不足」，不显示 0%。
        </span>
      </div>
      <div class="table-wrap">
        <StateBlock v-if="accuracyLoading && !accuracy.length" kind="loading" text="加载中…" />
        <StateBlock v-else-if="accuracyFailed && !accuracy.length" kind="error" :text="accuracyError" />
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
      <StateBlock v-else-if="latestFailed && !latestRows.length" kind="error" :text="latestError" />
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
        <StateBlock v-else-if="checksFailed && !checks.length" kind="error" :text="checksError" />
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