/* 回测页的会话状态与接口调度（等价 legacy 里除 DOM 渲染外的全部逻辑）：
   批次列表 / 批次详情 / 逐币明细缓存 / 冠军资金曲线与逐笔 / 提交 / 取消 / 提升。
   组件只读这个 reactive 对象，渲染与事件绑定都极薄，保证切换路由后状态可保持。 */
import { computed, effectScope, reactive, type ComputedRef } from 'vue'
import { useSectionRead } from '../../composables/useSectionRead'
import { ApiError, apiGet, apiPost } from '../../api/client'
import { EP } from '../../api/endpoints'
import { fmtInt, fmtTime } from '../../lib/format'
import { useUiStore } from '../../stores/ui'
import {
  BT_COIN_LIMIT,
  BT_EQUITY_LIMIT,
  BT_LIST_LIMIT,
  BT_TRADE_LIMIT,
  btBuildPayload,
  btCanPromote,
  btPromoteName,
  btStatusActive,
  BT_FORM_DEFAULTS,
  type BtEquityPoint,
  type BtResult,
  type BtRun,
  type BtRunDetailPayload,
  type BtRunsPayload,
  type BtSubmitFormState,
  type BtTrade
} from './btLogic'
import { emptyRangesForm } from './btRanges'

export function btErrText(err: unknown): string {
  if (err instanceof ApiError) return err.message
  if (err && typeof err === 'object' && 'message' in err) return String((err as { message: unknown }).message)
  return String(err)
}

export function btErrConflict(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const e = err as { status?: number; code?: string | number }
  return Number(e.status) === 409 || String(e.code) === 'CONFLICT'
}

export interface BtSession {
  state: {
    runs: BtRun[]
    runsLoading: boolean
    runsError: string
    runsTotal: number
    runsLoaded: boolean
    runsUpdated: number
    detailUpdated: number
    selectedId: number
    detail: BtRunDetailPayload | null
    detailLoading: boolean
    detailError: string
    expanded: Record<number, boolean>
    coins: Record<number, BtResult[]>
    coinsLoading: Record<number, boolean>
    champAggId: number
    champCoinId: number
    equity: BtEquityPoint[]
    equityLoading: boolean
    equityError: string
    trades: BtTrade[]
    tradesLoading: boolean
    tradesError: string
    error: string
    submitBusy: boolean
    cancelBusy: boolean
    promoteBusy: boolean
  }
  active: ComputedRef<boolean>
  champAgg: ComputedRef<BtResult | null>
  champCoin: ComputedRef<BtResult | null>
  champCoins: ComputedRef<BtResult[] | undefined>
  loadRuns: (silent?: boolean) => Promise<void>
  loadDetail: (id: number, silent?: boolean) => Promise<void>
  openRun: (id: number) => Promise<void>
  closeRun: () => void
  stopReads: () => void
  toggleResult: (row: BtResult) => Promise<void>
  loadCoins: (aggId: number, force?: boolean) => Promise<BtResult[] | null>
  loadEquity: (resultId: number) => Promise<void>
  loadTrades: (resultId: number) => Promise<void>
  loadChampion: () => Promise<void>
  pickCoin: (aggId: number, coinId: number) => Promise<void>
  submit: (form: BtSubmitFormState) => Promise<number>
  cancelRun: () => Promise<void>
  promote: () => Promise<void>
  setError: (msg: string) => void
  resetForm: () => BtSubmitFormState
}

export function newBtForm(): BtSubmitFormState {
  const next = Object.assign({}, BT_FORM_DEFAULTS)
  // ranges 是嵌套对象：浅拷贝会与 BT_FORM_DEFAULTS 共享，必须换成独立实例
  next.ranges = emptyRangesForm()
  return next
}

export function createBtSession(): BtSession {
  const ui = useUiStore()

  // 会话跨路由复用，读请求按分区取消。离页时保留已展示的数据。
  const reads = effectScope(true).run(() => ({
    list: useSectionRead<BtRunsPayload>(),
    detail: useSectionRead<BtRunDetailPayload>(),
    equity: useSectionRead<BtEquityPoint[]>(),
    trades: useSectionRead<BtTrade[]>()
  }))!
  const coinReads = new Map<number, ReturnType<typeof useSectionRead<BtResult[]>>>()

  const state = reactive({
    runs: [] as BtRun[],
    runsLoading: false,
    runsError: '',
    runsTotal: 0,
    runsLoaded: false,
    runsUpdated: 0,
    detailUpdated: 0,
    selectedId: 0,
    detail: null as BtRunDetailPayload | null,
    detailLoading: false,
    detailError: '',
    expanded: {} as Record<number, boolean>,
    coins: {} as Record<number, BtResult[]>,
    coinsLoading: {} as Record<number, boolean>,
    champAggId: 0,
    champCoinId: 0,
    equity: [] as BtEquityPoint[],
    equityLoading: false,
    equityError: '',
    trades: [] as BtTrade[],
    tradesLoading: false,
    tradesError: '',
    error: '',
    submitBusy: false,
    cancelBusy: false,
    promoteBusy: false
  })

  /* 并发保护：详情/曲线的请求序号，只接受最后一次发起的响应 */
  let detailSeq = 0
  let listSeq = 0
  let viewId = 0
  let championSeq = 0

  const active = computed(function () {
    const run = state.detail ? state.detail.run : null
    return !!run && btStatusActive(run.status)
  })

  const champAgg = computed(function (): BtResult | null {
    const d = state.detail
    if (d?.best && d.best.id === state.champAggId) return d.best
    if (!d || !state.champAggId) return null
    const list = d.results || []
    for (let i = 0; i < list.length; i++) {
      if (Number(list[i].id) === state.champAggId) return list[i]
    }
    return null
  })

  const champCoin = computed(function (): BtResult | null {
    const list = state.coins[state.champAggId]
    if (!list || !state.champCoinId) return null
    for (let i = 0; i < list.length; i++) {
      if (Number(list[i].id) === state.champCoinId) return list[i]
    }
    return null
  })

  const champCoins = computed(function (): BtResult[] | undefined {
    return state.coins[state.champAggId]
  })

  function setError(msg: string): void {
    state.error = msg || ''
  }

  async function loadRuns(silent?: boolean): Promise<void> {
    const seq = ++listSeq
    if (!silent) state.runsLoading = true
    const { list } = reads
    const ok = await list.load('runs', signal => apiGet(EP.strategyBacktests, { limit: BT_LIST_LIMIT }, signal))
    if (seq !== listSeq) return
    state.runsLoading = false
    if (!ok) {
      state.runsError = '加载批次列表失败：' + list.error.value
      if (!silent) ui.toast('加载回测批次失败：' + list.error.value, 'err')
      return
    }
    const data = list.data.value
    state.runs = Array.isArray(data?.items) ? data.items : []
    state.runsTotal = Number(data?.total) || state.runs.length
    state.runsLoaded = true
    state.runsUpdated = list.updated.value
    state.runsError = ''
  }

  function clearSeries() {
    ++championSeq
    viewId = 0
    reads.equity.clear()
    reads.trades.clear()
    state.equity = []
    state.trades = []
    state.equityError = state.tradesError = ''
    state.equityLoading = state.tradesLoading = false
  }

  function resetChampion() {
    state.champAggId = state.champCoinId = 0
    clearSeries()
  }

  function stopReads() {
    ++listSeq
    ++detailSeq
    ++championSeq
    for (const read of Object.values(reads)) read.clear()
    for (const read of coinReads.values()) read.clear()
    coinReads.clear()
    state.coinsLoading = {}
    state.runsLoading = state.detailLoading = state.equityLoading = state.tradesLoading = false
  }

  function closeRun() {
    ++detailSeq
    reads.detail.clear()
    for (const read of coinReads.values()) read.clear()
    coinReads.clear()
    state.selectedId = state.detailUpdated = 0
    state.detail = null
    state.detailLoading = false
    state.detailError = ''
    state.expanded = {}
    state.coins = {}
    state.coinsLoading = {}
    resetChampion()
  }

  async function loadDetail(id: number, silent?: boolean): Promise<void> {
    if (!id || id !== state.selectedId) return
    const seq = ++detailSeq
    if (!silent) state.detailLoading = true
    const { detail } = reads
    const ok = await detail.load(String(id), signal => apiGet(EP.strategyBacktest(String(id)), null, signal))
    if (seq !== detailSeq) return
    state.detailLoading = false
    const data = detail.data.value
    if (!ok || !data?.run) {
      state.detailError = '加载失败：' + (detail.error.value || '缺少批次信息')
      if (!silent) ui.toast(state.detailError, 'err')
      return
    }
    const results = Array.isArray(data.results) ? data.results : []
    state.detail = { ...data, results, resultTotal: data.resultTotal ?? results.length }
    state.detailUpdated = detail.updated.value
    state.detailError = ''
    const nextBest = Number(data.best?.id ?? results[0]?.id ?? 0)
    if (!nextBest) return resetChampion()
    if (state.champAggId !== nextBest && !results.some(row => row.id === state.champAggId)) {
      resetChampion()
      state.champAggId = nextBest
    }
    await loadChampion()
  }

  async function openRun(id: number): Promise<void> {
    if (!id) return
    if (id !== state.selectedId) closeRun()
    state.selectedId = id
    await loadDetail(id)
  }

  async function loadCoins(id: number, force?: boolean): Promise<BtResult[] | null> {
    if (!id || !state.selectedId) return null
    if (!force && state.coins[id]) return state.coins[id]
    const section = coinReads.get(id) ?? effectScope(true).run(() => useSectionRead<BtResult[]>())!
    coinReads.set(id, section)
    state.coinsLoading[id] = true
    const path = EP.strategyBacktestResults(String(state.selectedId), String(id))
    const ok = await section.load(path, signal => apiGet(path, { limit: BT_COIN_LIMIT }, signal))
    if (section !== coinReads.get(id)) return null
    delete state.coinsLoading[id]
    if (!ok) throw new Error(section.error.value)
    const list = section.data.value
    state.coins[id] = Array.isArray(list) ? list : []
    return state.coins[id]
  }

  function failure(msg: string, updated: number) {
    return '加载失败：' + msg + (updated ? ' · 上次成功 ' + fmtTime(updated) : '')
  }

  async function loadEquity(id: number): Promise<void> {
    const seq = championSeq
    const { equity } = reads
    const path = EP.strategyBacktestEquity(String(state.selectedId), String(id))
    state.equityLoading = true
    const ok = await equity.load(path, signal => apiGet(path, { limit: BT_EQUITY_LIMIT }, signal))
    if (seq !== championSeq) return
    state.equityLoading = false
    state.equityError = ok ? '' : failure(equity.error.value, equity.updated.value)
    if (ok) state.equity = equity.data.value ?? []
  }

  async function loadTrades(id: number): Promise<void> {
    const seq = championSeq
    const { trades } = reads
    const path = EP.strategyBacktestTrades(String(state.selectedId))
    state.tradesLoading = true
    const ok = await trades.load(path + ':' + id, signal => apiGet(path, { resultId: id, limit: BT_TRADE_LIMIT }, signal))
    if (seq !== championSeq) return
    state.tradesLoading = false
    state.tradesError = ok ? '' : failure(trades.error.value, trades.updated.value)
    if (ok) state.trades = trades.data.value ?? []
  }

  async function loadChampion(): Promise<void> {
    const aggId = state.champAggId
    const runId = state.selectedId
    if (!aggId || !runId) {
      resetChampion()
      return
    }
    const next = state.champCoinId || aggId
    if (next !== viewId) clearSeries()
    viewId = next
    const seq = ++championSeq
    try {
      await loadCoins(aggId)
    } catch (err) {
      ui.toast('加载冠军逐币明细失败：' + btErrText(err), 'err')
    }
    if (seq !== championSeq) return
    await Promise.all([loadEquity(viewId), loadTrades(viewId)])
  }

  async function pickCoin(aggId: number, coinId: number): Promise<void> {
    state.champAggId = Number(aggId) || 0
    state.champCoinId = Number(coinId) && Number(coinId) !== state.champAggId ? Number(coinId) : 0
    await loadChampion()
  }

  async function toggleResult(row: BtResult): Promise<void> {
    const id = Number(row.id)
    if (!id) return
    const open = !!state.expanded[id]
    const next = Object.assign({}, state.expanded)
    if (open) delete next[id]
    else next[id] = true
    state.expanded = next
    if (open) return
    if (state.coins[id]) return
    try {
      await loadCoins(id)
    } catch (err) {
      const rollback = Object.assign({}, state.expanded)
      delete rollback[id]
      state.expanded = rollback
      ui.toast('加载逐币明细失败：' + btErrText(err), 'err')
    }
  }

  async function submit(form: BtSubmitFormState): Promise<number> {
    if (state.submitBusy) return 0
    const built = btBuildPayload(form)
    if (!built.ok) {
      if (built.box) state.error = built.message
      ui.toast(built.message, 'err')
      return 0
    }
    state.submitBusy = true
    state.error = ''
    try {
      const data = await apiPost<{ runId: number; coinTotal: number; combosTotal: number; status: string }>(
        EP.strategyBacktests,
        built.body
      )
      ui.toast(
        '已创建回测 #' + data.runId + '，' + fmtInt(data.coinTotal) + ' 个币 × ' + fmtInt(data.combosTotal) + ' 个参数组合',
        'ok'
      )
      await openRun(Number(data.runId))
      await loadRuns(true)
      return Number(data.runId) || 0
    } catch (err) {
      const msg = btErrConflict(err)
        ? '已有批次在跑，先取消或等它结束（' + btErrText(err) + '）'
        : '创建回测失败：' + btErrText(err)
      state.error = msg
      ui.toast(msg, 'err')
      return 0
    } finally {
      state.submitBusy = false
    }
  }

  async function cancelRun(): Promise<void> {
    const id = state.selectedId
    if (!id || state.cancelBusy) return
    state.cancelBusy = true
    const ok = await ui.confirmDialog(
      '取消回测批次',
      '<p>确认取消回测 <span class="mono">#' + id + '</span>？</p>' +
        '<p class="muted">已完成的中间结果会保留，未跑完的部分标记为已取消。</p>',
      '确认取消'
    )
    if (!ok || id !== state.selectedId) {
      state.cancelBusy = false
      return
    }
    try {
      const data = await apiPost<{ runId: number; canceled: boolean; status: string }>(EP.strategyBacktestCancel(String(id)))
      const status = data && data.status ? data.status : ''
      ui.toast('已取消回测 #' + id + '（' + status + '）', 'ok')
      await loadRuns(true)
      await loadDetail(id, true)
    } catch (err) {
      ui.toast('取消回测失败：' + btErrText(err), 'err')
    } finally {
      state.cancelBusy = false
    }
  }

  async function promote(): Promise<void> {
    if (state.promoteBusy) return
    const row = champAgg.value
    const runId = state.selectedId
    if (!runId) return
    if (!btCanPromote(row)) {
      ui.toast('只有聚合结果（segment=ALL）可以提升为候选策略', 'err')
      return
    }
    const target = row as BtResult
    const name = btPromoteName(runId, target.rank, Number(target.id))
    state.promoteBusy = true
    try {
      const data = await apiPost<{ id: number; name: string }>(EP.strategyBacktestPromote(String(runId)), null, {
        resultId: target.id,
        name: name
      })
      ui.toast('已提升为候选策略 #' + data.id + '（' + data.name + '）', 'ok')
      ui.touchRefresh()
    } catch (err) {
      ui.toast('提升为候选策略失败：' + btErrText(err), 'err')
    } finally {
      state.promoteBusy = false
    }
  }

  return {
    state,
    active,
    champAgg,
    champCoin,
    champCoins,
    loadRuns,
    loadDetail,
    openRun,
    closeRun,
    stopReads,
    toggleResult,
    loadCoins,
    loadEquity,
    loadTrades,
    loadChampion,
    pickCoin,
    submit,
    cancelRun,
    promote,
    setError,
    resetForm: newBtForm
  }
}

/* 页面级单例：legacy 的 ui.bt 是模块级状态，切路由再回到本页仍显示上次的批次与展开项 */
let pageSession: BtSession | null = null

export function btPageSession(): BtSession {
  if (!pageSession) pageSession = createBtSession()
  return pageSession
}
