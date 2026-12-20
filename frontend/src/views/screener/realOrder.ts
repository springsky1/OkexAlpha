/* 选币筛选 → 真实 OKX 合约马丁（contract_dca）：类型、状态文案与预检纯逻辑（vitest 直接测） */

export interface RealStatus {
  realEnabled: boolean
  realEnabledConfigured?: boolean
  realEnabledOverride?: boolean | null
  realEnabledSource?: string
  confirmPhrase?: string
  updatedAt?: string | null
  updatedBy?: string | null
  persistError?: string | null
  tradingEnabled?: boolean
  mode?: string
  liveAllowed: boolean
  blockers?: string[]
  ready?: boolean
  strategyValid?: boolean
  realStrategyId?: number | null
  realInitOrdAmtUsd?: number | null
  maxOrdersPerRun?: number
  maxOpenOrders?: number
  dailyCapUsd?: number
  usedTodayUsd?: number
  remainingTodayUsd?: number
  activeOrders?: number
  claimedOrders?: number
  note?: string
}

export interface RealBotRow {
  id?: number
  signalId?: number
  snapshotId?: number | null
  instId?: string
  side?: string
  status?: string
  algoId?: string | null
  strategyId?: number | null
  initOrdAmt?: number | null
  safetyOrdAmt?: number | null
  investmentUsd?: number | null
  notionalUsd?: number | null
  error?: string | null
  createdAtMs?: number
  updatedAtMs?: number
}

export interface RealParams {
  side?: string
  leverage?: number
  maxSafetyOrds?: number
  pxSteps?: number
  pxStepsMult?: number
  layerStepConfiguredPct?: number
  tpPct?: number
  slPct?: number
  initOrdAmt?: number
  safetyOrdAmt?: number
  minSz?: number
  investmentUsd?: number
  notionalUsd?: number
  layerStepWarnings?: string[]
}

export interface RealPreview {
  instId?: string
  algoOrdType?: string
  body?: Record<string, unknown>
  params?: RealParams
  notice?: string
  directionGate?: { allowed?: boolean; reason?: string | null }
}

export interface RealPreviewItem {
  signalId: number
  snapshotId?: number | null
  instId: string
  side?: string
  rank?: number | null
  status?: string
  eligible: boolean
  reasons?: string[]
  warnings?: string[]
  preview?: RealPreview | null
  realBot?: RealBotRow | null
}

export interface RealPreviewOneResp {
  signal?: Record<string, unknown>
  item: RealPreviewItem
  status?: RealStatus
}

export interface RealPreviewBatchResp {
  snapshotId?: number | null
  items?: RealPreviewItem[]
  count?: number
  eligibleCount?: number
  status?: RealStatus
}

export interface RealCreatedResp {
  signal?: Record<string, unknown>
  algoId?: string | null
  instId?: string
  params?: RealParams | null
  investmentUsd?: number
  notionalUsd?: number
  notice?: string
}

export interface RealBatchResp {
  snapshotId?: number | null
  requestedLimit?: number
  created?: RealCreatedResp[]
  skipped?: RealPreviewItem[]
  failed?: RealPreviewItem[]
  createdCount?: number
  status?: RealStatus
}

export function normalizeRealStatus(raw: unknown): RealStatus | null {
  if (!raw || typeof raw !== 'object') return null
  const s = raw as RealStatus
  return typeof s.realEnabled === 'boolean' ? s : null
}

export function normalizeRealOrders(raw: unknown): RealBotRow[] {
  if (!raw || typeof raw !== 'object') return []
  const rows = (raw as { orders?: unknown }).orders
  return Array.isArray(rows) ? rows as RealBotRow[] : []
}

export function realStatusReady(status: RealStatus | null | undefined): boolean {
  if (!status) return false
  return !!status.realEnabled && !!status.liveAllowed && status.strategyValid !== false && status.ready !== false
}

export function realStatusSummary(status: RealStatus | null | undefined): string {
  if (!status) return '真实开单状态不可用'
  if (!status.realEnabled) return '真实开单未启用'
  if (status.strategyValid === false) return '配置的真实策略不存在'
  if (!status.liveAllowed) return '实盘门禁未通过'
  if (status.ready === false) return '真实开单未就绪'
  return '真实开单已就绪'
}

export function realBlockerLines(status: RealStatus | null | undefined): string[] {
  if (!status) return ['真实开单状态不可用']
  const out: string[] = []
  if (!status.realEnabled) {
    out.push(status.realEnabledSource === 'PAGE' || status.realEnabledOverride === false
      ? '真实开单已由页面手动关闭（可在此页重新开启）'
      : '真实开单开关未启用（okx.strategy.screener.real-enabled=false）')
  }
  if (status.persistError) out.push('开关持久化异常：' + status.persistError)
  if (status.strategyValid === false) out.push('配置的真实策略不存在（real-strategy-id=' + (status.realStrategyId ?? 'null') + '）')
  if (!status.liveAllowed) {
    const blockers = Array.isArray(status.blockers) ? status.blockers.filter(Boolean) : []
    out.push('实盘门禁未通过' + (blockers.length ? '：' + blockers.join('；') : ''))
  }
  return out
}

export function realSideText(side: unknown): string {
  const s = String(side ?? '').toUpperCase()
  if (s === 'LONG' || s === 'BUY') return '做多'
  if (s === 'SHORT' || s === 'SELL') return '做空'
  return s || '-'
}

export function realOrderStatusLabel(status: unknown): string {
  const s = String(status ?? '').toUpperCase()
  if (s === 'CLAIMED') return '提交中'
  if (s === 'CREATED') return '已创建'
  if (s === 'FAILED') return '失败'
  return s || '-'
}

function numText(v: unknown): string {
  if (v === null || v === undefined || v === '') return '-'
  const n = Number(v)
  return Number.isFinite(n) ? String(n) : '-'
}

function usdText(v: unknown): string {
  return numText(v) === '-' ? '-' : numText(v) + ' U'
}

function pctText(v: unknown): string {
  return numText(v) === '-' ? '-' : numText(v) + '%'
}

export interface RealParamRow { label: string; value: string }

export function realParamsRows(params: RealParams | null | undefined): RealParamRow[] {
  if (!params || typeof params !== 'object') return []
  return [
    { label: '方向', value: realSideText(params.side) },
    { label: '杠杆', value: numText(params.leverage) + 'x' },
    { label: '首单保证金', value: usdText(params.initOrdAmt) },
    { label: '每层补单保证金', value: usdText(params.safetyOrdAmt) },
    { label: '最大补单层数', value: numText(params.maxSafetyOrds) },
    { label: '层距', value: pctText(params.pxSteps) },
    { label: '止盈 / 止损', value: pctText(params.tpPct) + ' / ' + pctText(params.slPct) },
    { label: '投入保证金', value: usdText(params.investmentUsd) },
    { label: '总名义价值', value: usdText(params.notionalUsd) }
  ]
}

/* 预检不通过的真实原因（优先展示，不隐藏） */
export function realItemReasons(item: RealPreviewItem | null | undefined): string[] {
  if (!item) return []
  const out: string[] = []
  for (const r of Array.isArray(item.reasons) ? item.reasons : []) {
    if (r && !out.includes(String(r))) out.push(String(r))
  }
  const gate = item.preview?.directionGate
  if (gate && gate.allowed === false) {
    const line = '方向确认未通过：' + (gate.reason || '原因未知')
    if (!out.some(x => x.includes('方向确认未通过'))) out.push(line)
  }
  return out
}

export function realItemWarnings(item: RealPreviewItem | null | undefined): string[] {
  if (!item) return []
  const out: string[] = []
  for (const w of Array.isArray(item.warnings) ? item.warnings : []) {
    if (w && !out.includes(String(w))) out.push(String(w))
  }
  const gate = item.preview?.directionGate
  if (gate && gate.allowed === false) out.push('方向闸门：' + (gate.reason || '未通过'))
  for (const w of Array.isArray(item.preview?.params?.layerStepWarnings) ? item.preview!.params!.layerStepWarnings! : []) {
    if (w && !out.includes('层距提示：' + w)) out.push('层距提示：' + w)
  }
  return out
}

/* 页面上“确认真实开单”按钮可用性的唯一判断；后端仍会重新完整预检 */
export function realTakeGuard(item: RealPreviewItem | null | undefined, status: RealStatus | null | undefined): string {
  if (!item) return '缺少预检结果'
  if (!item.eligible) return realItemReasons(item)[0] || '预检未通过'
  if (!status) return '真实开单状态未知'
  if (!realStatusReady(status)) return '真实开单未就绪：' + realStatusSummary(status)
  return ''
}

export function realBatchCounts(resp: RealBatchResp | null | undefined): { created: number; skipped: number; failed: number } {
  const created = Array.isArray(resp?.created) ? resp!.created!.length : (resp?.createdCount ?? 0)
  const skipped = Array.isArray(resp?.skipped) ? resp!.skipped!.length : 0
  const failed = Array.isArray(resp?.failed) ? resp!.failed!.length : 0
  return { created, skipped, failed }
}

export function realBatchSummary(resp: RealBatchResp | null | undefined): string {
  const c = realBatchCounts(resp)
  return '已创建 ' + c.created + ' 笔 · 跳过 ' + c.skipped + ' 笔 · 失败 ' + c.failed + ' 笔'
}

export function eligibleCount(items: RealPreviewItem[] | null | undefined): number {
  return (Array.isArray(items) ? items : []).filter(it => it && it.eligible === true).length
}

/* 页面手动开启/关闭选币真实开单开关（后端持久化到 okx_runtime_setting，开启需确认口令） */
export const REAL_ENABLE_CONFIRM = 'CONFIRM-ENABLE-REAL-ORDER'

export interface RealSwitchBody {
  enabled: boolean
  actor: string
  confirm?: string
}

export function realConfirmPhrase(status: RealStatus | null | undefined): string {
  const phrase = status && typeof status.confirmPhrase === 'string' ? status.confirmPhrase.trim() : ''
  return phrase || REAL_ENABLE_CONFIRM
}

export function realSwitchBody(enabled: boolean, confirm?: string, actor = 'web'): RealSwitchBody {
  const body: RealSwitchBody = { enabled, actor }
  if (enabled) body.confirm = confirm ?? ''
  return body
}

export function realSwitchSourceText(status: RealStatus | null | undefined): string {
  if (!status) return ''
  if (status.realEnabledSource === 'PAGE') {
    const parts = ['页面手动设置']
    if (status.updatedBy) parts.push('操作人 ' + status.updatedBy)
    if (status.updatedAt) parts.push('更新于 ' + status.updatedAt)
    return parts.join(' · ')
  }
  const configured = status.realEnabledConfigured ?? status.realEnabled
  return '跟随 yml 默认（okx.strategy.screener.real-enabled=' + (configured ? 'true' : 'false') + '）'
}
