<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { fmtTime, parseServerTime } from '../../lib/format'
import { actionText, pinnedText, type ObjectView, type RuleMeta } from './v3'
import { analyze, kinds, labels, metrics, reasons, riskLevels, type Snapshot, type Row } from './overview'

type Source = 'coins' | 'bots' | 'system'
const props = defineProps<{
  visible: boolean
  coins: ObjectView[]
  bots: ObjectView[]
  system: Snapshot | null
  rules: RuleMeta[]
  received: Record<Source, number>
  busy: Record<Source, boolean>
}>()
const scope = ref('priority')
const search = ref(''), level = ref(''), rule = ref('')
const dialog = ref<HTMLDialogElement>()
const selected = ref('')
const titles = computed(() => new Map(props.rules.map(r => [r.id, r.title])))
function title(id: string) { return titles.value.get(id) || id }
const rows = computed(() => {
  const s = props.system
  const others = s?.objects ?? [s?.portfolio, s?.system].filter((o): o is ObjectView => !!o?.objectId)
  return analyze([...props.coins, ...props.bots, ...others], s ?? {})
})
const current = computed(() => rows.value.filter(r => !r.history))
const history = computed(() => rows.value.filter(r => r.history))
const alarms = computed(() => history.value.filter(r => riskLevels.includes(r.level)))
const gaps = computed(() => current.value.filter(r => r.gap))
const overdue = computed(() => current.value.flatMap(row => row.stale
  .filter(c => c.level === 'CRITICAL' || c.level === 'WARN').map(c => ({ row, c }))))
const selectedRow = computed(() => rows.value.find(r => r.key === selected.value))
const ruleIds = computed(() => [...new Set(rows.value.flatMap(r => r.all.map(c => c.rule)))].sort())
const complete = computed(() => Object.values(props.received).every(Boolean))
const status = (part: Source) => props.busy[part] ? '加载中…' : '不可用'
const cards = computed(() => {
  const coins = current.value.filter(r => r.obj.objectKind === 'COIN')
  const bots = current.value.filter(r => r.obj.objectKind === 'BOT' && !r.missing)
  const system = current.value.filter(r => ['PORTFOLIO', 'SYSTEM'].includes(r.obj.objectKind))
  return [
    { key: 'coins', title: '币种风险', base: coins, hint: `原始最高未知 ${coins.filter(r => r.obj.worstLevel === 'UNKNOWN').length}` },
    { key: 'bots', title: '本地未关闭机器人风险', base: bots, hint: `缺档案 ${current.value.filter(r => r.obj.objectKind === 'BOT' && r.missing).length}` },
    { key: 'system', title: '组合与系统', base: system, hint: '' }
  ].map(card => {
    const alerts = card.base.filter(r => r.risks.length)
    const key = card.key as Source
    return { ...card, key, alerts,
      value: props.received[key] ? `${alerts.length} / ${card.base.length}` : status(key),
      distribution: riskLevels.map(l => ({ level: l, count: alerts.filter(r => r.level === l).length }))
    }
  })
})
const gapCounts = computed(() => [
  { key: 'unknown', label: '未知', count: gaps.value.filter(r => r.all.some(c => c.level === 'UNKNOWN')).length },
  { key: 'empty', label: '未检', count: gaps.value.filter(r => !r.all.length).length },
  { key: 'stale', label: '过期', count: gaps.value.filter(r => r.stale.length).length },
  { key: 'verify', label: '待核实', count: gaps.value.filter(r => r.missing || r.all.some(c => c.status === '待核实')).length }
])
const charts = computed(() => (['risk', 'gap'] as const).map(key => ({
  key, title: key === 'risk' ? '风险原因' : '缺口原因', items: reasons(current.value, key)
})))
const options: Record<string, string> = { priority: '优先检查', risk: '当前风险', coins: '币种风险', bots: '机器人风险',
  system: '组合与系统风险', gap: '数据缺口', unknown: '含未知规则', empty: '未检查', stale: '过期', verify: '待核实',
  all: '全部非历史对象', history: '历史告警', closed: '全部已关闭' }
function pick(key: string, id = "") {
  scope.value = key
  rule.value = id
  level.value = search.value = ''
}
const filtered = computed(() => {
  const key = scope.value
  const card = cards.value.find(c => c.key === key)
  const source = card?.alerts ?? ({
    history: alarms.value, closed: history.value, gap: gaps.value, all: current.value,
    risk: current.value.filter(r => r.risks.length),
    unknown: gaps.value.filter(r => r.all.some(c => c.level === 'UNKNOWN')),
    empty: gaps.value.filter(r => !r.all.length), stale: gaps.value.filter(r => r.stale.length),
    verify: gaps.value.filter(r => r.missing || r.all.some(c => c.status === '待核实'))
  } as Record<string, Row[]>)[key] ?? current.value.filter(r => r.risks.length || r.gap)
  const q = search.value.trim().toLowerCase()
  return source.filter(row => {
    const checks = key === 'gap' ? row.gaps : key === 'risk' || card ? row.risks : row.all
    return (!level.value || row.level === level.value) && (!rule.value || checks.some(c => c.rule === rule.value)) &&
      `${row.obj.objectId} ${row.obj.bot?.instId || ''}`.toLowerCase().includes(q)
  })
})
function main(row: Row) {
  return row.all.find(c => c.rule === rule.value) ?? row.primary
}
function open(row: Row) {
  selected.value = row.key
  dialog.value?.showModal?.()
}
watch(() => props.visible && !!selectedRow.value, visible => { if (!visible) dialog.value?.close?.() })
</script>

<template>
  <div class="health-overview">
    <div class="summary-grid">
      <button v-for="card in cards" :key="card.key" class="stat" :data-scope="card.key"
        :aria-pressed="scope === card.key" @click="pick(card.key)">
        <span>{{ card.title }}</span>
        <strong>{{ card.value }}</strong>
        <template v-if="received[card.key]">
          <span class="track"><i v-for="d in card.distribution" :key="d.level" :data-level="d.level"
            :style="{ width: 100 * d.count / (card.base.length || 1) + '%' }" /></span>
          <span v-if="card.key === 'system'" class="legend">
            <b v-for="k in ['PORTFOLIO','SYSTEM']" :key="k" :data-level="card.base.find(r => r.obj.objectKind === k)?.level">
              {{ kinds[k] }} {{ labels[card.base.find(r => r.obj.objectKind === k)?.level || 'UNKNOWN'] }}
            </b>
          </span>
          <span v-else class="legend"><b v-for="d in card.distribution" :key="d.level" :data-level="d.level">
            {{ labels[d.level] }} {{ d.count }}</b></span>
          <small>{{ card.hint || '两个类别分别取最高等级' }}</small>
        </template>
      </button>
      <button class="stat" data-scope="gap" :aria-pressed="scope === 'gap'" @click="pick('gap')">
        <span>数据缺口 · 非历史对象</span>
        <strong>{{ complete || current.length ? `${gaps.length} / ${current.length}` : '—' }}</strong>
        <span class="track"><i :style="{ width: 100 * gaps.length / (current.length || 1) + '%' }" /></span>
        <span class="legend"><b v-for="g in gapCounts.slice(0, 3)" :key="g.key">{{ g.label }} {{ g.count }}</b></span>
        <small>{{ complete ? '缺口与风险可重叠，不可相加' : '仅统计已加载对象' }}</small>
      </button>
    </div>
    <div class="strip">
      <span>风险含严重、警告、观察 · 超过 3 个体检周期视为过期</span>
      <button data-scope="history" :disabled="!received.bots" @click="pick('history')">
        历史告警 {{ received.bots ? `${alarms.length} / ${history.length}` : '—' }} · 本地已关闭 ›
      </button>
    </div>
    <div v-if="overdue.length" class="overdue" role="status">
      <button v-for="{ row, c } in overdue" :key="row.key + c.rule" @click="open(row)">
        过期{{ labels[c.level] }} · {{ row.obj.objectId }} · {{ title(c.rule) }} · {{ fmtTime(c.time) }}
      </button>
    </div>
    <div class="workbench">
      <section class="card queue">
        <header><h2>优先检查</h2><span class="result-count">{{ filtered.length }} 个对象</span>
          <button @click="pick('priority')">重置筛选</button></header>
        <div class="filters">
          <select v-model="scope" aria-label="对象范围"><option v-for="(name, key) in options" :key="key" :value="key">{{ name }}</option></select>
          <input v-model="search" type="search" aria-label="搜索币种或机器人 ID" placeholder="币种 / 机器人 ID" />
          <select v-model="level" aria-label="最高等级"><option value="">全部等级</option>
            <option v-for="(name, key) in labels" :key="key" :value="key">{{ name }}</option></select>
          <select v-model="rule" aria-label="规则"><option value="">全部规则</option>
            <option v-for="id in ruleIds" :key="id" :value="id">{{ title(id) }}</option></select>
        </div>
        <div class="chips"><button v-for="g in gapCounts" :key="g.key" :aria-pressed="scope === g.key" @click="pick(g.key)">
          {{ g.label }} {{ g.count }}</button></div>
        <div :key="scope + rule + level + search" class="row-list">
          <button v-for="r in filtered" :key="r.key" class="risk-row" @click="open(r)">
            <span><b>{{ r.obj.objectId }}</b><small>{{ kinds[r.obj.objectKind] }} {{ r.obj.bot?.instId }}</small></span>
            <span><b class="badge" :data-level="r.level">{{ labels[r.level] }}</b>
              <small v-if="r.history">历史</small><small v-else-if="r.gap">{{ r.missing ? '缺档案' : !r.all.length ? '未检' : '含缺口' }}</small></span>
            <span>{{ main(r) ? title(main(r)!.rule) : '尚未检查' }}
              <small v-if="main(r)">{{ main(r)!.status }} · {{ labels[main(r)!.level] }} · {{ metrics(main(r)!)[0] || '无关键值' }}</small></span>
            <small>{{ fmtTime(main(r)?.time) }} ›</small>
          </button>
        </div>
        <p v-if="!filtered.length" class="muted">{{ !complete ? '部分数据未就绪，请查看上方状态' : '没有符合筛选的对象' }}</p>
        <p class="muted">本地未关闭不等于交易所正在运行；本页不据此判断实际持仓。</p>
      </section>
      <aside class="card">
        <header><h2>原因分布</h2><small>按规则去重 · 对象数</small></header>
        <section v-for="chart in charts" :key="chart.key" class="reason-group">
          <h3>{{ chart.title }}</h3>
          <p v-if="!chart.items.length" class="muted">暂无可统计规则</p>
          <button v-for="item in chart.items" :key="item.id" :data-reason="item.id"
            :aria-pressed="scope === chart.key && rule === item.id" @click="pick(chart.key, item.id)">
            <span>{{ title(item.id) }}</span><b>{{ item.count }}</b>
            <span class="track"><i :class="chart.key" :style="{width: 100 * item.count / chart.items[0].count + '%'}" /></span>
          </button>
        </section>
      </aside>
    </div>
    <dialog ref="dialog" aria-label="判定依据" @close="selected = ''">
      <template v-if="selectedRow">
        <header><h2>{{ selectedRow.obj.objectId }}</h2><button autofocus @click="dialog?.close()">关闭 ×</button></header>
        <p><b :data-level="selectedRow.level">{{ selectedRow.history ? '历史' : '当前' }}{{ labels[selectedRow.level] }}</b>
          · 原始最高{{ labels[selectedRow.obj.worstLevel] }} · {{ kinds[selectedRow.obj.objectKind] }}</p>
        <p v-if="selectedRow.missing">缺少本地档案，待核实。</p>
        <p v-if="selectedRow.history">本地关闭时间：{{ fmtTime(parseServerTime(selectedRow.obj.bot.closedAt)) }}</p>
        <p class="muted">{{ selectedRow.obj.note }}</p>
        <p v-if="!selectedRow.all.length">暂无规则判定，未检查。</p>
        <article v-for="c in selectedRow.all" :key="c.rule">
          <h3><b :data-level="c.level">{{ labels[c.level] }}</b> · {{ title(c.rule) }}</h3>
          <small>{{ c.rule }} · {{ c.status }} · {{ fmtTime(c.time) }}</small>
          <p>实际值：{{ metrics(c).join(' · ') || '未提供' }}</p>
          <p>阈值：{{ metrics(c, true).join(' · ') || '未提供' }}</p>
          <p>上次等级：{{ labels[c.prevLevel || ''] || '—' }} · 确认 {{ c.confirmationCount ?? '—' }} 次</p>
          <p>建议动作：{{ actionText(c.nextAction) }} · {{ pinnedText(c) || '未静音' }}</p>
          <details><summary>原始指标</summary><pre>{{ JSON.stringify(c.metric ?? {}, null, 2) }}</pre></details>
        </article>
        <h3>最近判定流水</h3>
        <p v-if="!selectedRow.obj.recentVerdicts?.length" class="muted">暂无流水</p>
        <article v-for="v in selectedRow.obj.recentVerdicts" :key="v.id">
          <small>{{ fmtTime(parseServerTime(v.checkedAt)) }} · {{ title(v.rule) }} · {{ labels[v.level] }}</small>
          <p>{{ v.message }}</p>
        </article>
      </template>
    </dialog>
  </div>
</template>

<style scoped>
.health-overview { --ink:var(--color-brand-ink); font-variant-numeric:tabular-nums; overflow-wrap:anywhere }
.summary-grid,.workbench,.filters,.risk-row { display:grid; gap:12px }
.summary-grid { grid-template-columns:repeat(4,minmax(0,1fr)) }
button { font:inherit; color:inherit; text-align:left; background:none; padding:0; border:0; cursor:pointer; min-width:0 }
button:hover,button[aria-pressed=true] { color:var(--ink); background:var(--color-brand-soft) }
.stat { display:flex; flex-direction:column; gap:8px; padding:16px; border-radius:var(--radius); border:1px solid var(--color-border); background:var(--color-bg-panel); box-shadow:var(--shadow) }
.stat:hover,.stat[aria-pressed=true] { border-color:var(--color-brand) }
.stat strong { font-size:24px; letter-spacing:-.5px; line-height:1.35 }
.track { display:flex; background:var(--color-bg-track); border-radius:6px; height:6px; width:100%; overflow:hidden }
i { background:currentColor; color:var(--color-text-muted) }
[data-level=CRITICAL] { color:var(--color-state-danger-fg); --wash:var(--color-state-danger-bg) }
[data-level=WARN],i.risk { color:var(--color-state-warn-fg); --wash:var(--color-state-warn-bg) }
[data-level=WATCH] { color:var(--ink); --wash:var(--color-brand-soft) }
[data-level=OK] { color:var(--color-state-ok-fg); --wash:var(--color-state-ok-bg) }
[data-level=UNKNOWN] { color:var(--color-text-muted) }
.legend,.strip,header,.chips { display:flex; gap:8px; flex-wrap:wrap; align-items:center }
.legend,small,.muted,.strip,.chips { font-size:12px; color:var(--color-text-muted) }
small { display:block; line-height:1.65 }
.strip { justify-content:space-between; margin:12px 0 }
.strip button,header button { color:var(--ink); font-weight:600 }
.overdue { padding:10px; margin-bottom:12px; background:var(--color-state-warn-bg); color:var(--color-state-warn-fg); max-height:92px; overflow:auto; border-radius:var(--radius) }
.overdue button { display:block; padding:3px }
.workbench { grid-template-columns:minmax(0,2fr) minmax(250px,1fr); align-items:start }
.card,.filters > * { min-width:0 }
h2,h3 { margin:0; font-size:15px }
h3 { font-size:14px }
header { margin-bottom:14px }
header button { margin-left:auto }
.result-count,.badge,.chips button { font-size:12px; padding:4px 8px; border-radius:6px; background:var(--wash,var(--color-bg-code)) }
.chips button[aria-pressed=true] { background:var(--color-brand-soft) }
.filters { grid-template-columns:1fr 1.35fr 1fr 1.3fr; gap:6px }
.filters > * { width:100%; padding:7px; border:1px solid var(--color-border-control); border-radius:var(--radius-sm); color:var(--color-text); background:var(--color-bg-panel) }
.chips,.muted { margin:10px 0 0 }
.row-list { margin-top:12px; overflow:auto; max-height:540px }
.risk-row { width:100%; grid-template-columns:minmax(0,1fr) 62px minmax(0,1.5fr) 90px; padding:12px 4px; align-items:center; border-top:1px solid var(--color-border) }
.risk-row small { margin-top:4px }
.reason-group { border-top:1px solid var(--color-border); padding:14px 0; max-height:315px; overflow:auto }
.reason-group button { display:grid; grid-template-columns:1fr auto; gap:6px; padding:8px 4px; width:100% }
.reason-group .track { grid-column:1/-1 }
dialog { margin:0 0 0 auto; width:min(490px,100%); height:100dvh; max-height:100dvh; max-width:100%; border:0; background:var(--color-bg-panel); color:var(--color-text); padding:0 20px 20px; overscroll-behavior:contain }
dialog::backdrop { background:var(--color-overlay) }
dialog header { position:sticky; top:0; padding:18px 0; background:var(--color-bg-panel); border-bottom:1px solid var(--color-border) }
article { margin:14px 0; padding:14px; background:var(--color-bg-subtle); border-radius:var(--radius) }
dialog p,summary { margin:7px 0 }
summary { color:var(--ink); cursor:pointer }
pre { white-space:pre-wrap; overflow-wrap:anywhere }
@media(max-width:1180px) { .summary-grid,.filters { grid-template-columns:repeat(2,minmax(0,1fr)) } .risk-row { grid-template-columns:1fr 1fr } }
@media(max-width:900px) { .workbench { grid-template-columns:minmax(0,1fr) } }
@media(max-width:540px) { .summary-grid { grid-template-columns:minmax(0,1fr) } .stat { padding:12px; gap:5px } .risk-row { grid-template-columns:minmax(0,1.4fr) minmax(0,1fr) } }
</style>
