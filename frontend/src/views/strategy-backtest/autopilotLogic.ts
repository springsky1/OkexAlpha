/* 自动寻优（策略回测页开关）的纯逻辑：默认值、镜像后端的校验、payload 组装与文案。
   后端 AutopilotService.merge 是最终裁判，这里先拦一遍让页面即时报错，两边边界保持一致。 */
import { ApiError } from '../../api/client'

export const AP_INTERVALS = [1, 2, 3, 7]
export const AP_BARS = ['1m', '5m', '15m', '1H', '4H', '1D']
/* 与后端对齐的护栏（不是业务上限）：coinLimit 600 = 全市场 live SWAP；
   combos 100000 = 网格展开护栏 ParamRanges.DEFAULT_EXPAND_LIMIT；
   maxRealOrders 500 = 笔数护栏，真正的金额限制是日名义额上限与已有持仓。 */
export const AP_LIMITS = {
  coinLimitMin: 1,
  coinLimitMax: 600,
  combosMin: 1,
  combosMax: 100000,
  intervalDaysMin: 1,
  intervalDaysMax: 30,
  maxRealOrdersMin: 1,
  maxRealOrdersMax: 500
}

/* 参数范围预设：与后端 AutopilotService.presetKeys() 同序同名（default + ParamPresets 四个 + all）。
   预设决定这一轮遍历哪些参数范围、以及回测走哪种策略形态（okx_dca = 机器人口径）。
   all = 按目录顺序逐一遍历，取第一个出候选的批次（顺序天然偏保守）。 */
export type ApPresetKey = 'default' | 'conservative' | 'balanced' | 'aggressive' | 'okx_dca' | 'all'

export const AP_PRESETS: { key: ApPresetKey; label: string; note: string }[] = [
  { key: 'default', label: '默认网格', note: '后端内置 648 组默认网格，本地马丁回放口径' },
  { key: 'conservative', label: '保守', note: '低杠杆、浅加仓、紧止盈，回撤最小' },
  { key: 'balanced', label: '均衡', note: '杠杆与加仓深度居中，兼顾收益与回撤' },
  { key: 'aggressive', label: '激进', note: '高杠杆、深层加仓与宽止盈，弹性最大' },
  { key: 'okx_dca', label: 'OKX合约马丁', note: '按 OKX App 合约马丁格尔页面区间；走真实机器人口径（首层等差 + 每层最小张数）' },
  { key: 'all', label: '全部（逐一遍历）', note: '按默认→保守→均衡→激进→OKX合约马丁顺序逐批回测，取第一个出候选的预设' }
]

export const AP_PRESET_KEYS: ApPresetKey[] = AP_PRESETS.map((p) => p.key)

/** 归一化 preset：未知/空白回落到 default（与后端 merge 的白名单回落一致）。 */
export function apPresetOf(raw: unknown): ApPresetKey {
  const key = typeof raw === 'string' ? raw.trim().toLowerCase() : ''
  return (AP_PRESET_KEYS as string[]).includes(key) ? (key as ApPresetKey) : 'default'
}

export function apPresetLabel(key: string): string {
  const hit = AP_PRESETS.find((p) => p.key === apPresetOf(key))
  return hit ? hit.label : '默认网格'
}

/* ------------------------------------------------------------------ 四维参数范围（杠杆 / 最大层数 / 层间距 / 金额倍率）
   后端 ParamRanges 的镜像：null 维度 = 沿用内置网格；组合数口径与 ParamRanges.combos() 一致。 */
export interface ApRange { min: number | null; max: number | null; step: number | null }

export interface ApRangeSet {
  leverage?: ApRange | null
  maxLayers?: ApRange | null
  layerStepPct?: ApRange | null
  layerScale?: ApRange | null
  takeProfitPct?: ApRange | null
  stopLossPct?: ApRange | null
  sides?: string[] | null
}

export const AP_RANGE_KEYS = ['leverage', 'maxLayers', 'layerStepPct', 'layerScale'] as const
export type ApRangeKey = (typeof AP_RANGE_KEYS)[number]
export const AP_RANGE_LABELS: Record<ApRangeKey, string> = { leverage: '杠杆', maxLayers: '最大层数', layerStepPct: '层间距', layerScale: '金额倍率' }
/* 内置网格各维取值个数（ParamSampler.LEVERAGES/MAX_LAYERS/LAYER_STEPS/LAYER_SCALES/TAKE_PROFITS/STOP_LOSSES 的 length） */
export const AP_RANGE_FALLBACK_COUNTS: Record<string, number> = { leverage: 3, maxLayers: 3, layerStepPct: 3, layerScale: 2, takeProfitPct: 3, stopLossPct: 2 }
const AP_INT_MAX = 2147483647

function apRangeNum(raw: unknown): number | null {
  if (raw === '' || raw === null || raw === undefined) return null
  const v = typeof raw === 'string' ? Number(raw) : raw
  return typeof v === 'number' && Number.isFinite(v) ? v : null
}

function apNormalizeRange(raw: unknown): ApRange | null {
  if (!raw || typeof raw !== 'object') return null
  const src = raw as Record<string, unknown>
  const min = apRangeNum(src.min); const max = apRangeNum(src.max); const step = apRangeNum(src.step)
  if (min === null && max === null && step === null) return null
  return { min, max, step }
}

/** 把接口返回的范围集收敛成 {六维 Range + sides}；缺维度为 null；全空返回 null。 */
export function apNormalizeRanges(raw: unknown): ApRangeSet | null {
  if (!raw || typeof raw !== 'object') return null
  const src = raw as Record<string, unknown>
  const out: ApRangeSet = {
    leverage: apNormalizeRange(src.leverage),
    maxLayers: apNormalizeRange(src.maxLayers),
    layerStepPct: apNormalizeRange(src.layerStepPct),
    layerScale: apNormalizeRange(src.layerScale),
    takeProfitPct: apNormalizeRange(src.takeProfitPct),
    stopLossPct: apNormalizeRange(src.stopLossPct),
    sides: Array.isArray(src.sides) ? src.sides.map(String) : null
  }
  const any = AP_RANGE_KEYS.some((key) => out[key] !== null) || out.takeProfitPct != null || out.stopLossPct != null
  return any ? out : null
}

/** 四维（页面可编辑）归一化：返回 4 个 Range，缺维度给 { min: null, max: null, step: null }。 */
export function apFourRanges(raw: unknown): Record<ApRangeKey, ApRange> {
  const src = apNormalizeRanges(raw) || {}
  const result = {} as Record<ApRangeKey, ApRange>
  for (const key of AP_RANGE_KEYS) {
    const range = src[key]
    result[key] = range ? { min: range.min, max: range.max, step: range.step } : { min: null, max: null, step: null }
  }
  return result
}

/** 四维预置值文案（页面备注用）：每维输出 min / max / step，缺失维度省略，全缺返回空串。 */
export function apRangePresetText(ranges: ApRangeSet | null | undefined): string {
  if (!ranges) return ''
  const parts: string[] = []
  for (const key of AP_RANGE_KEYS) {
    const range = ranges[key]
    if (!range) continue
    const min = apRangeNum(range.min); const max = apRangeNum(range.max); const step = apRangeNum(range.step)
    const text = min === null || max === null || step === null ? '未设置' : String(min) + ' / ' + String(max) + ' / ' + String(step)
    parts.push(AP_RANGE_LABELS[key] + ' ' + text)
  }
  return parts.join(' · ')
}

/** 某一维的取值个数（后端 ParamRanges.count 口径）：Range 缺省按内置个数；给了但不合法返回 0。 */
export function apRangeCount(range: ApRange | null | undefined, fallbackCount: number, integral: boolean): number {
  if (!range) return fallbackCount
  const min = apRangeNum(range.min); const max = apRangeNum(range.max); const step = apRangeNum(range.step)
  if (min === null || max === null || step === null || !(step > 0) || max < min) return 0
  if (integral) {
    const span = Math.round(max) - Math.round(min)
    const stride = Math.max(1, Math.round(step))
    let values = Math.floor(span / stride) + 1
    if (span % stride !== 0) values += 1
    return Math.min(AP_INT_MAX, values)
  }
  const raw = (max - min) / step
  const eps = 1e-9 * Math.max(1, Math.abs(raw))
  const steps = Math.max(0, Math.floor(raw + eps))
  return Math.min(AP_INT_MAX, steps + 1)
}

function apMulRanges(left: number, right: number): number {
  if (left <= 0 || right <= 0) return 0
  if (left > AP_INT_MAX / right) return AP_INT_MAX
  return Math.min(AP_INT_MAX, left * right)
}

/** 参数网格组合数（与后端 ParamRanges.combos() 同口径；sides 空 = 双向 ×2）。 */
export function apRangesCombos(ranges: ApRangeSet | null | undefined): number {
  const src = ranges || {}
  let total = 1
  total = apMulRanges(total, apRangeCount(src.leverage, AP_RANGE_FALLBACK_COUNTS.leverage, true))
  total = apMulRanges(total, apRangeCount(src.maxLayers, AP_RANGE_FALLBACK_COUNTS.maxLayers, true))
  total = apMulRanges(total, apRangeCount(src.layerStepPct, AP_RANGE_FALLBACK_COUNTS.layerStepPct, false))
  total = apMulRanges(total, apRangeCount(src.layerScale, AP_RANGE_FALLBACK_COUNTS.layerScale, false))
  total = apMulRanges(total, apRangeCount(src.takeProfitPct, AP_RANGE_FALLBACK_COUNTS.takeProfitPct, false))
  total = apMulRanges(total, apRangeCount(src.stopLossPct, AP_RANGE_FALLBACK_COUNTS.stopLossPct, false))
  const sides = Array.isArray(src.sides) ? src.sides.length : 0
  total = apMulRanges(total, sides > 0 ? sides : 2)
  return total
}

/** 自定义四维 + 预设的 TP/SL/sides 合并成后端实际使用的范围（null 维度回落预设）。 */
export function apMergeRanges(custom: ApRangeSet | Record<ApRangeKey, ApRange> | null | undefined, base: ApRangeSet | null | undefined): ApRangeSet {
  const c = (custom || {}) as ApRangeSet
  const b = base || {}
  return {
    leverage: c.leverage ?? b.leverage ?? null,
    maxLayers: c.maxLayers ?? b.maxLayers ?? null,
    layerStepPct: c.layerStepPct ?? b.layerStepPct ?? null,
    layerScale: c.layerScale ?? b.layerScale ?? null,
    takeProfitPct: b.takeProfitPct ?? null,
    stopLossPct: b.stopLossPct ?? null,
    sides: b.sides ?? null
  }
}

/** 四维范围校验（止盈/止损/方向取预设，页面不暴露）。返回空串表示通过。 */
export function apValidateRanges(ranges: ApRangeSet | null | undefined): string {
  if (!ranges) return ''
  const specs: Array<{ key: ApRangeKey; integral: boolean; min: number; minExclusive: boolean; max: number | null }> = [
    { key: 'leverage', integral: true, min: 1, minExclusive: false, max: 125 },
    { key: 'maxLayers', integral: true, min: 1, minExclusive: false, max: 50 },
    { key: 'layerStepPct', integral: false, min: 0, minExclusive: true, max: null },
    { key: 'layerScale', integral: false, min: 1, minExclusive: false, max: null }
  ]
  for (const spec of specs) {
    const range = ranges[spec.key]
    if (!range) continue
    const label = AP_RANGE_LABELS[spec.key]
    const min = apRangeNum(range.min); const max = apRangeNum(range.max); const step = apRangeNum(range.step)
    if (min === null || max === null || step === null) return label + '范围需要同时填写 min / max / step'
    if (min > max) return label + '范围的 min 不能大于 max'
    if (spec.integral) {
      if (!Number.isInteger(min) || !Number.isInteger(max)) return label + '的 min / max 必须是整数'
      if (!Number.isInteger(step) || step < 1) return label + '的步长必须是 >=1 的整数'
    } else if (!(step > 0)) {
      return label + '的步长必须大于 0'
    }
    if (spec.minExclusive ? !(min > spec.min) : !(min >= spec.min)) {
      return label + '的 min 必须' + (spec.minExclusive ? ' > ' : ' >= ') + spec.min
    }
    if (spec.max !== null && max > spec.max) return label + '的 max 不能超过 ' + spec.max
  }
  return ''
}

/* 开单类型：页面下拉是两个开关的唯一真源，口径与后端 AutopilotService.orderTypeFlags 一致。
   NONE = 仅回测不开单；SHADOW = 只开影子单；REAL = 只开真实单；BOTH = 影子 + 真实（双轨）。 */
export type ApOrderType = 'NONE' | 'SHADOW' | 'REAL' | 'BOTH'

export const AP_ORDER_TYPES: { value: ApOrderType; label: string; desc: string }[] = [
  { value: 'NONE', label: '仅回测（不开单）', desc: '只跑回测与候选筛选，不提升、不开任何单' },
  { value: 'SHADOW', label: '只开影子单', desc: '提升候选后跑影子 tick，只记虚拟账本，不碰交易所' },
  { value: 'REAL', label: '只开真实单', desc: '提升候选后逐币创建 OKX 官方合约马丁机器人（contract_dca）：首单保证金 = 平台最小名义 ÷ 杠杆（不低于 2U），要求 REAL 模式 + 门禁放行' },
  { value: 'BOTH', label: '影子 + 真实（双轨）', desc: '影子按目标名义逐层回放；真实按机器人口径建仓（首层等差加仓 + 每层最小张数）。逐笔比对看方向/价格/层数，名义差异属预期' }
]

export function apOrderTypeOf(autoShadow: boolean, autoReal: boolean): ApOrderType {
  if (autoShadow && autoReal) return 'BOTH'
  if (autoReal) return 'REAL'
  return autoShadow ? 'SHADOW' : 'NONE'
}

export function apOrderFlags(type: ApOrderType | string): { autoShadow: boolean; autoReal: boolean } {
  switch (String(type || '').toUpperCase()) {
    case 'NONE': return { autoShadow: false, autoReal: false }
    case 'REAL': return { autoShadow: false, autoReal: true }
    case 'BOTH': return { autoShadow: true, autoReal: true }
    default: return { autoShadow: true, autoReal: false }
  }
}

export function apOrderLabel(type: ApOrderType | string): string {
  const hit = AP_ORDER_TYPES.find((t) => t.value === String(type || '').toUpperCase())
  return hit ? hit.label : '只开影子单'
}

export function apOrderDesc(type: ApOrderType | string): string {
  const hit = AP_ORDER_TYPES.find((t) => t.value === String(type || '').toUpperCase())
  return hit ? hit.desc : ''
}

/* 回测耗时预估的标定值（2026-11-19 生产机实测，线程 2，1m，90 天窗口，648 组组合）：
   run 896：6 币 = 18.92s；run 897：24 币 = 46.93s；run 899：543 币（全市场）= 1196.1s。
   以 run 899 为准的边际成本 = (1196.1 − 10) / 543 ≈ 2.19s/币，取 2.4s/币（约 10% 安全垫）；
   小样本拟合的 1.556s/币偏乐观（前 24 个币里数据较短的币占比偏高），不再采用。
   其他 bar 周期按 bar 数等比缩放（固定窗口下 bar 数 ∝ 1/bar 秒数）。 */
export const AP_ESTIMATE_BASE_SECONDS = 10
export const AP_ESTIMATE_SECONDS_PER_COIN = 2.4
export const AP_ESTIMATE_REF_COMBOS = 648

/* 各 bar 相对 1m 的 bar 数占比（固定 90 天窗口下） */
export const AP_BAR_SECONDS: Record<string, number> = {
  '1m': 60,
  '5m': 300,
  '15m': 900,
  '1H': 3600,
  '4H': 14400,
  '1D': 86400
}

/** 预估单批回测耗时（秒）：币数 × 组合数 / 参考组合数 × 1m 占比。 */
export function apEstimateSeconds(config: { coinLimit: number; combos: number; bar: string }): number {
  const barSec = AP_BAR_SECONDS[config.bar] || 60
  const combos = Math.max(1, Math.floor(config.combos || 0))
  const coins = Math.max(1, Math.floor(config.coinLimit || 0))
  return AP_ESTIMATE_BASE_SECONDS +
    AP_ESTIMATE_SECONDS_PER_COIN * coins * (combos / AP_ESTIMATE_REF_COMBOS) * (60 / barSec)
}

/** 预估文案：分钟级取整，超过 2 小时给「x.x 小时」。 */
export function apEstimateLabel(config: { coinLimit: number; combos: number; bar: string }): string {
  const seconds = apEstimateSeconds(config)
  if (seconds < 60) return '约 ' + Math.max(1, Math.round(seconds)) + ' 秒'
  if (seconds < 7200) return '约 ' + Math.round(seconds / 60) + ' 分钟'
  return '约 ' + (seconds / 3600).toFixed(1) + ' 小时'
}

export interface AutopilotConfig {
  enabled: boolean
  intervalDays: number
  runAt: string
  bar: string
  coinLimit: number
  combos: number
  autoPromote: boolean
  autoShadow: boolean
  autoReal: boolean
  /* 开单类型（派生自上面两个开关，也是页面下拉的绑定值） */
  orderType: ApOrderType
  maxRealOrders: number
  /* 参数范围预设：决定这一轮遍历哪些范围、回测走哪种策略形态 */
  preset: ApPresetKey
  /* 自定义四维参数范围（页面可编辑并随配置保存）；null = 沿用预设内置范围 */
  paramRanges?: ApRangeSet | null
  updatedBy?: string | null
  updatedAt?: string | null
}

export interface AutopilotSchedule {
  dueAt?: string | null
  dueAtMs?: number | null
  isDue?: boolean
  zone?: string
}

export type ApOutcome = 'PROMOTED' | 'NO_CANDIDATE' | 'BLOCKED_BY_RISK' | 'INTERRUPTED' | 'ERROR' | 'SKIPPED' | ''

export interface ApRunProgress {
  preset?: string | null
  presetIndex?: number | null
  presetCount?: number | null
  phase?: string | null
  status?: string | null
  coinDone?: number | null
  coinTotal?: number | null
  combosDone?: number | null
  combosTotal?: number | null
  refineDone?: number | null
  refineTotal?: number | null
  percent: number
  elapsedMs?: number | null
  etaSeconds?: number | null
  stale?: boolean
  updatedAt?: string | null
}

export interface AutopilotRun {
  id: number
  trigger: string
  status: string
  storedStatus?: string | null
  outcome?: ApOutcome | string | null
  backtestRunId?: number | null
  strategyId?: number | null
  shadowOpened: number
  realOpened: number
  detail?: unknown
  note?: string | null
  error?: string | null
  startedAt?: string | null
  finishedAt?: string | null
  durationMs?: number
  hasDetail?: boolean
  progress?: ApRunProgress | null
}

export interface AutopilotRunBatch {
  preset?: string
  bot?: string
  backtestRunId?: number | null
  backtestStatus?: string | null
  phase?: string | null
  coinDone?: number | null
  coinTotal?: number | null
  combosDone?: number | null
  combosTotal?: number | null
  refineDone?: number | null
  refineTotal?: number | null
  verdicts?: Record<string, number> | null
  candidateResultId?: number | null
  status?: string | null
}

export interface AutopilotRunDetail extends AutopilotRun {
  config?: Record<string, unknown> | null
  detail?: Record<string, unknown> | null
  batches?: AutopilotRunBatch[]
  blockedReasons?: string[]
  strategy?: { id?: number; name?: string } | null
  candidateResultId?: number | null
  chosenPreset?: string | null
}

export interface AutopilotTrading {
  mode?: string
  liveAllowed?: boolean
  tradingEnabled?: boolean
  realReady?: boolean
  dailyCapUsd?: number | null
  dailyUsedUsd?: number | null
  blockers?: string[]
  error?: string
}

export interface AutopilotStatus {
  config: AutopilotConfig
  schedule: AutopilotSchedule
  lastRun: AutopilotRun | null
  running: boolean
  backtestRunning: boolean
  trading: AutopilotTrading
  limits?: Record<string, unknown>
}

export interface AutopilotPayload {
  enabled: boolean
  intervalDays: number
  runAt: string
  bar: string
  coinLimit: number
  combos: number
  autoPromote: boolean
  autoShadow: boolean
  autoReal: boolean
  orderType: ApOrderType
  maxRealOrders: number
  preset: string
  actor: string
  paramRanges?: Record<string, ApRange | null> | null
}

export type ApPayloadResult = { ok: true; payload: AutopilotPayload } | { ok: false; error: string }

/** 后端 Config.defaults() 的前端镜像：默认关闭、每天 09:30、1m、12 币、400 组、自动影子、不自动真实。 */
export const AP_DEFAULTS: AutopilotConfig = {
  enabled: false,
  intervalDays: 1,
  runAt: '09:30',
  bar: '1m',
  coinLimit: 12,
  combos: 400,
  autoPromote: true,
  autoShadow: true,
  autoReal: false,
  orderType: 'SHADOW',
  maxRealOrders: 3,
  preset: 'default',
  paramRanges: null,
  updatedBy: null,
  updatedAt: null
}

function num(raw: unknown, fallback: number): number {
  const v = typeof raw === 'string' ? Number(raw) : raw
  return typeof v === 'number' && Number.isFinite(v) ? v : fallback
}

function bool(raw: unknown, fallback: boolean): boolean {
  return typeof raw === 'boolean' ? raw : fallback
}

function text(raw: unknown, fallback: string): string {
  return typeof raw === 'string' && raw.trim() !== '' ? raw.trim() : fallback
}

/** 把接口返回值收敛成完整配置：字段缺失或类型不对都退回默认值，避免模板里出现 undefined。 */
export function apNormalizeConfig(raw: unknown): AutopilotConfig {
  const src = raw && typeof raw === 'object' ? (raw as Record<string, unknown>) : {}
  return {
    enabled: bool(src.enabled, AP_DEFAULTS.enabled),
    intervalDays: num(src.intervalDays, AP_DEFAULTS.intervalDays),
    runAt: text(src.runAt, AP_DEFAULTS.runAt),
    bar: text(src.bar, AP_DEFAULTS.bar),
    coinLimit: num(src.coinLimit, AP_DEFAULTS.coinLimit),
    combos: num(src.combos, AP_DEFAULTS.combos),
    autoPromote: bool(src.autoPromote, AP_DEFAULTS.autoPromote),
    autoShadow: bool(src.autoShadow, AP_DEFAULTS.autoShadow),
    autoReal: bool(src.autoReal, AP_DEFAULTS.autoReal),
    orderType: apOrderTypeOf(bool(src.autoShadow, AP_DEFAULTS.autoShadow), bool(src.autoReal, AP_DEFAULTS.autoReal)),
    maxRealOrders: num(src.maxRealOrders, AP_DEFAULTS.maxRealOrders),
    preset: apPresetOf(src.preset),
    paramRanges: apNormalizeRanges(src.paramRanges),
    updatedBy: typeof src.updatedBy === 'string' ? src.updatedBy : null,
    updatedAt: typeof src.updatedAt === 'string' ? src.updatedAt : null
  }
}

/** 严格 24 小时制 HH:mm（后端也是 length===5 + 严格回写比对）。 */
export function apClockValid(value: string): boolean {
  return /^([01][0-9]|2[0-3]):[0-5][0-9]$/.test(String(value || '').trim())
}

export function apIntervalLabel(days: number): string {
  return Number(days) === 1 ? '每天' : '每 ' + Number(days) + ' 天'
}

/** 与后端 merge 一致的边界校验，返回空串表示通过。
 *  trading 传入时额外校验「选真实单」的前提（REAL 模式 + trading.enabled），未传则只校验静态边界。 */
export function apValidate(config: AutopilotConfig, trading?: AutopilotTrading | null): string {
  if (!Number.isInteger(config.intervalDays) || config.intervalDays < AP_LIMITS.intervalDaysMin ||
    config.intervalDays > AP_LIMITS.intervalDaysMax) {
    return 'interval_days 必须在 ' + AP_LIMITS.intervalDaysMin + '~' + AP_LIMITS.intervalDaysMax + ' 之间'
  }
  if (!apClockValid(config.runAt)) return 'run_at 必须是 HH:mm（24 小时制）'
  if (!AP_BARS.includes(config.bar)) return 'bar 不是支持的周期：' + config.bar
  if (!Number.isInteger(config.coinLimit) || config.coinLimit < AP_LIMITS.coinLimitMin ||
    config.coinLimit > AP_LIMITS.coinLimitMax) {
    return 'coinLimit 必须在 ' + AP_LIMITS.coinLimitMin + '~' + AP_LIMITS.coinLimitMax + ' 之间'
  }
  if (!Number.isInteger(config.combos) || config.combos < AP_LIMITS.combosMin || config.combos > AP_LIMITS.combosMax) {
    return 'combos 必须在 ' + AP_LIMITS.combosMin + '~' + AP_LIMITS.combosMax + ' 之间'
  }
  if (!Number.isInteger(config.maxRealOrders) || config.maxRealOrders < AP_LIMITS.maxRealOrdersMin ||
    config.maxRealOrders > AP_LIMITS.maxRealOrdersMax) {
    return 'maxRealOrders 必须在 ' + AP_LIMITS.maxRealOrdersMin + '~' + AP_LIMITS.maxRealOrdersMax + ' 之间'
  }
  if (!AP_ORDER_TYPES.some((t) => t.value === config.orderType)) {
    return 'orderType 不是支持的开单类型：' + config.orderType
  }
  const rangesError = apValidateRanges(config.paramRanges)
  if (rangesError) return rangesError
  if (config.orderType !== 'NONE' && !config.autoPromote) {
    return '开单类型不是「仅回测」时，必须打开 autoPromote（影子/真实单都挂在提升后的策略上）'
  }
  if (trading !== undefined) {
    const flags = apOrderFlags(config.orderType)
    if (flags.autoReal) {
      const gate = apRealGate(trading)
      if (!gate.allowed) return gate.reason
    }
  }
  return ''
}

export function apBuildPayload(config: AutopilotConfig, actor: string,
  trading?: AutopilotTrading | null): ApPayloadResult {
  const error = apValidate(config, trading)
  if (error) return { ok: false, error }
  const flags = apOrderFlags(config.orderType)
  return {
    ok: true,
    payload: {
      enabled: config.enabled,
      intervalDays: config.intervalDays,
      runAt: String(config.runAt).trim(),
      bar: config.bar,
      coinLimit: config.coinLimit,
      combos: config.combos,
      autoPromote: config.autoPromote,
      autoShadow: flags.autoShadow,
      autoReal: flags.autoReal,
      orderType: config.orderType,
      maxRealOrders: config.maxRealOrders,
      preset: apPresetOf(config.preset),
      actor: String(actor || '').trim() || 'web',
      paramRanges: config.paramRanges ? apFourRanges(config.paramRanges) : null
    }
  }
}

/** autoReal 勾选框的可用性：只有 REAL 模式 + 门禁放行 + 配置打开才允许。 */
export function apRealGate(trading: AutopilotTrading | null | undefined): { allowed: boolean; reason: string } {
  const t = trading || {}
  if (t.tradingEnabled !== true) return { allowed: false, reason: '配置里 okx.strategy.trading.enabled=false' }
  if (String(t.mode || '') !== 'REAL') return { allowed: false, reason: '当前交易模式是 ' + (t.mode || 'UNKNOWN') + '，需切到 REAL' }
  if (t.liveAllowed !== true) {
    const blockers = Array.isArray(t.blockers) && t.blockers.length ? '：' + t.blockers.join(' | ') : ''
    return { allowed: false, reason: '交易门禁未放行' + blockers }
  }
  return { allowed: true, reason: '' }
}

const RUN_LABELS: Record<string, string> = {
  RUNNING: '运行中',
  DONE: '已完成',
  FAILED: '失败',
  SKIPPED: '已跳过'
}

export function apRunStatusLabel(status: string): string {
  return RUN_LABELS[String(status || '').toUpperCase()] || String(status || '-')
}

const OUTCOME_LABELS: Record<string, string> = {
  PROMOTED: '已提升',
  NO_CANDIDATE: '无候选',
  BLOCKED_BY_RISK: '风控未提升',
  INTERRUPTED: '已中断',
  ERROR: '执行失败',
  SKIPPED: '已跳过'
}

export function apOutcomeLabel(outcome: unknown): string {
  return OUTCOME_LABELS[String(outcome || '').toUpperCase()] || ''
}

/** 页面主标签：运行中显示“运行中”，否则优先显示结果分类（把“回测完成但被风控拦下”与真正失败区分开）。 */
export function apRunBadge(run: AutopilotRun | null | undefined): string {
  if (!run) return '-'
  const outcome = String(run.outcome || '').toUpperCase()
  if (run.status === 'RUNNING') return '运行中'
  if (outcome === 'BLOCKED_BY_RISK') return '回测完成 · 风控未提升'
  if (outcome === 'INTERRUPTED') return '已中断'
  if (outcome === 'ERROR') return '执行失败'
  if (outcome === 'PROMOTED') return '已提升'
  if (outcome === 'NO_CANDIDATE') return '无候选'
  if (outcome === 'SKIPPED') return '已跳过'
  return apRunStatusLabel(run.status)
}

export function apRunBadgeClass(run: AutopilotRun | null | undefined): string {
  if (!run) return 'muted'
  if (run.status === 'RUNNING') return 'warn'
  const outcome = String(run.outcome || '').toUpperCase()
  if (outcome === 'PROMOTED') return 'ok'
  if (outcome === 'BLOCKED_BY_RISK' || outcome === 'NO_CANDIDATE' || outcome === 'SKIPPED') return 'muted'
  if (outcome === 'ERROR' || outcome === 'INTERRUPTED') return 'err'
  return apRunStatusClass(run.status)
}

/** 进度文案：阶段 + 当前批内比例；有 ETA 显示剩余时间，样本不足显示“估算中”，长时间无进展显示“可能停滞”。 */
export function apProgressText(run: AutopilotRun | null | undefined): string {
  if (!run) return ''
  if (run.status === 'RUNNING' && run.progress && run.progress.stale) return '可能停滞（3 分钟无进展）'
  const p = run.progress
  if (!p) return run.status === 'RUNNING' ? '等待进度…' : ''
  const phase = String(p.phase || '').toUpperCase() === 'REFINE' ? '精调' : (p.phase ? '粗筛' : '')
  const preset = p.preset ? '预设 ' + p.preset + (p.presetIndex && p.presetCount ? ' ' + p.presetIndex + '/' + p.presetCount : '') : ''
  const bits: string[] = []
  if (preset) bits.push(preset)
  if (phase) bits.push(phase)
  if (run.status === 'RUNNING') {
    bits.push(Math.round(Number(p.percent || 0)) + '%')
    if (p.phase && String(p.phase).toUpperCase() === 'REFINE' && Number(p.refineTotal || 0) > 0) {
      bits.push('精调 ' + Number(p.refineDone || 0) + '/' + Number(p.refineTotal || 0))
    } else if (Number(p.combosTotal || 0) > 0) {
      bits.push('组合 ' + Number(p.combosDone || 0) + '/' + Number(p.combosTotal || 0))
    }
    if (Number(p.etaSeconds || 0) > 0) bits.push('预计剩余 ' + apEtaText(Number(p.etaSeconds)))
    else if (Number(p.elapsedMs || 0) < 5000) bits.push('估算中')
  }
  return bits.filter(Boolean).join(' · ')
}

export function apEtaText(seconds: number): string {
  const s = Math.max(0, Math.round(seconds))
  if (s < 60) return s + ' 秒'
  const m = Math.floor(s / 60)
  if (m < 60) return m + ' 分钟'
  return Math.floor(m / 60) + ' 小时 ' + (m % 60) + ' 分'
}

export function apDurationText(ms: unknown): string {
  const n = Number(ms || 0)
  if (!Number.isFinite(n) || n <= 0) return '-'
  return apEtaText(n / 1000)
}

export function apRunStatusClass(status: string): string {
  switch (String(status || '').toUpperCase()) {
    case 'DONE':
      return 'ok'
    case 'FAILED':
      return 'err'
    case 'RUNNING':
      return 'warn'
    default:
      return 'muted'
  }
}

/** Asia/Shanghai 固定 +08:00（无夏令时），不依赖浏览器时区，测试可复现。 */
export function apFmtLocal(ms: number): string {
  const d = new Date(Number(ms) + 8 * 3600_000)
  const p = (n: number): string => String(n).padStart(2, '0')
  return d.getUTCFullYear() + '-' + p(d.getUTCMonth() + 1) + '-' + p(d.getUTCDate()) +
    ' ' + p(d.getUTCHours()) + ':' + p(d.getUTCMinutes())
}

export function apNextRunLabel(status: AutopilotStatus | null | undefined, nowMs: number): string {
  if (!status || !status.config || !status.config.enabled) return '未启用'
  const due = status.schedule && typeof status.schedule.dueAtMs === 'number' ? status.schedule.dueAtMs : null
  if (due === null) return '排期未知'
  if (due <= Number(nowMs)) return '已到期（等待下一轮调度）· ' + apFmtLocal(due)
  return '下次 ' + apFmtLocal(due)
}

export function apSummary(run: AutopilotRun | null | undefined): string {
  if (!run) return '还没有运行记录'
  const parts: string[] = [apRunStatusLabel(run.status)]
  if (run.backtestRunId) parts.push('回测 #' + run.backtestRunId)
  if (run.strategyId) parts.push('策略 #' + run.strategyId)
  parts.push('影子 ' + Number(run.shadowOpened || 0))
  parts.push('真实 ' + Number(run.realOpened || 0))
  return parts.join(' · ')
}

function parseDetail(raw: unknown): Record<string, unknown> {
  if (raw && typeof raw === 'object') return raw as Record<string, unknown>
  if (typeof raw === 'string' && raw.trim() !== '') {
    try {
      const parsed = JSON.parse(raw)
      return parsed && typeof parsed === 'object' ? (parsed as Record<string, unknown>) : {}
    } catch (err) {
      return {}
    }
  }
  return {}
}

/** 运行详情：把 JSON detail 摊成可读行（候选 id、判档分布、影子 tick、真实单闸门原因）。 */
export function apDetailLines(run: AutopilotRun | null | undefined): string[] {
  if (!run) return []
  const detail = parseDetail(run.detail)
  const lines: string[] = []
  if (detail.candidateResultId) lines.push('候选结果 #' + String(detail.candidateResultId))
  const verdicts = detail.verdicts
  if (verdicts && typeof verdicts === 'object') {
    const parts = Object.keys(verdicts as Record<string, unknown>)
      .map((k) => k + ' ' + String((verdicts as Record<string, unknown>)[k]))
    if (parts.length) lines.push('判档：' + parts.join(' · '))
  }
  if (detail.strategyName) lines.push('提升为策略：' + String(detail.strategyName))
  const shadow = detail.shadowTick
  if (shadow && typeof shadow === 'object') {
    const s = shadow as Record<string, unknown>
    lines.push('影子 tick：开 ' + Number(s.opened || 0) + ' / 加仓 ' + Number(s.layered || 0) +
      ' / 平 ' + Number(s.closed || 0) + ' / 覆盖策略 ' + Number(s.strategies || 0))
  }
  if (detail.shadowError) lines.push('影子异常：' + String(detail.shadowError))
  if (detail.realSkip) lines.push('真实单跳过：' + String(detail.realSkip))
  if (detail.realError) lines.push('真实单失败：' + String(detail.realError))
  if (detail.timeoutMinutes) lines.push('回测超时：' + String(detail.timeoutMinutes) + ' 分钟')
  return lines
}

export function apErrText(err: unknown): string {
  if (err instanceof ApiError) return err.message
  const e = err as { message?: string }
  return (e && e.message) || String(err)
}
