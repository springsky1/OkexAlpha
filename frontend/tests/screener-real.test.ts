import { describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import RealOrderDialog from '../src/views/screener/RealOrderDialog.vue'
import RealOrderPanel from '../src/views/screener/RealOrderPanel.vue'
import ScreenerView from '../src/views/ScreenerView.vue'
import { apiGet, apiPost } from '../src/api/client'
import { EP } from '../src/api/endpoints'
import {
  eligibleCount,
  normalizeRealOrders,
  normalizeRealStatus,
  realBatchCounts,
  realBatchSummary,
  realBlockerLines,
  realConfirmPhrase,
  realItemReasons,
  realItemWarnings,
  realOrderStatusLabel,
  realParamsRows,
  realSideText,
  realStatusReady,
  realStatusSummary,
  realSwitchBody,
  realSwitchSourceText,
  realTakeGuard,
  REAL_ENABLE_CONFIRM,
  type RealPreviewItem,
  type RealStatus
} from '../src/views/screener/realOrder'
import { useUiStore } from '../src/stores/ui'

vi.mock('../src/api/client', () => ({ apiGet: vi.fn(), apiPost: vi.fn() }))

const READY: RealStatus = {
  realEnabled: true, liveAllowed: true, ready: true, strategyValid: true,
  realStrategyId: 7, maxOrdersPerRun: 3, maxOpenOrders: 10,
  dailyCapUsd: 50, usedTodayUsd: 1.2, remainingTodayUsd: 48.8,
  activeOrders: 0, claimedOrders: 0
}

function item(patch: Partial<RealPreviewItem> = {}): RealPreviewItem {
  const base: RealPreviewItem = {
    signalId: 1, snapshotId: 8, instId: 'BTC-USDT-SWAP', side: 'LONG', rank: 1, eligible: true,
    reasons: [], warnings: [],
    preview: {
      instId: 'BTC-USDT-SWAP', algoOrdType: 'contract_dca',
      params: {
        side: 'LONG', leverage: 5, maxSafetyOrds: 4, pxSteps: 0.8, tpPct: 2, slPct: 5,
        initOrdAmt: 0.04, safetyOrdAmt: 0.05, investmentUsd: 0.24, notionalUsd: 1.2
      }
    },
    realBot: null
  }
  return Object.assign({}, base, patch)
}

function sig(patch: Record<string, unknown> = {}) {
  return Object.assign({
    id: 1, snapshotId: 8, instId: 'BTC-USDT-SWAP', side: 'LONG', rule: 'ALWAYS_IN',
    score: 82.5, rank: 1, priceAtSignal: 61000, signalTsMs: Date.now(), ttlMs: 900000,
    status: 'PENDING', rejectReason: null, shadowPositionId: null
  }, patch)
}

function mountPage() {
  const pinia = createPinia()
  setActivePinia(pinia)
  return mount(ScreenerView, { global: { plugins: [pinia] } })
}

describe('真实开单状态纯逻辑', () => {
  it('状态归一化、摘要与阻断原因', () => {
    expect(normalizeRealStatus(null)).toBe(null)
    expect(normalizeRealStatus({ liveAllowed: true })).toBe(null)
    expect(normalizeRealStatus({ realEnabled: false, liveAllowed: false })?.realEnabled).toBe(false)
    expect(realStatusSummary(null)).toBe('真实开单状态不可用')
    expect(realStatusSummary({ ...READY, realEnabled: false })).toBe('真实开单未启用')
    expect(realStatusSummary({ ...READY, strategyValid: false })).toBe('配置的真实策略不存在')
    expect(realStatusSummary({ ...READY, liveAllowed: false })).toBe('实盘门禁未通过')
    expect(realStatusSummary({ ...READY, ready: false })).toBe('真实开单未就绪')
    expect(realStatusSummary(READY)).toBe('真实开单已就绪')
    expect(realStatusReady(null)).toBe(false)
    expect(realStatusReady({ ...READY, ready: undefined })).toBe(true)
    expect(realBlockerLines(null)).toEqual(['真实开单状态不可用'])
    const lines = realBlockerLines({ ...READY, liveAllowed: false, blockers: ['REAL_ACCOUNT', '', 'REAL_POSITION_LIMIT'] })
    expect(lines).toEqual(['实盘门禁未通过：REAL_ACCOUNT；REAL_POSITION_LIMIT'])
    expect(realBlockerLines({ ...READY, realEnabled: false, strategyValid: false, liveAllowed: false })).toHaveLength(3)
  })

  it('预检原因去重并合并方向闸门，警告带层距前缀', () => {
    const bad = item({
      eligible: false, reasons: ['同币已有存活机器人', '同币已有存活机器人'],
      preview: { ...item().preview!, directionGate: { allowed: false, reason: '趋势向下' } }
    })
    expect(realItemReasons(bad)).toEqual(['同币已有存活机器人', '方向确认未通过：趋势向下'])
    expect(realItemWarnings(bad)).toEqual(['方向闸门：趋势向下'])
    const warned = item({ warnings: ['层距低于波动下界', '层距低于波动下界'], preview: { params: { layerStepWarnings: ['建议加大层距'] } } })
    expect(realItemWarnings(warned)).toEqual(['层距低于波动下界', '层距提示：建议加大层距'])
    expect(realItemReasons(null)).toEqual([])
  })

  it('确认按钮守卫：预检不通过优先展示原因，其次要求状态就绪', () => {
    const bad = item({ eligible: false, reasons: ['每日额度不足'] })
    expect(realTakeGuard(bad, READY)).toBe('每日额度不足')
    expect(realTakeGuard(item(), null)).toBe('真实开单状态未知')
    expect(realTakeGuard(item(), { ...READY, realEnabled: false })).toContain('真实开单未就绪')
    expect(realTakeGuard(item(), READY)).toBe('')
  })

  it('参数行、方向文案、状态文案与批量计数', () => {
    expect(realSideText('LONG')).toBe('做多')
    expect(realSideText('SELL')).toBe('做空')
    expect(realSideText('')).toBe('-')
    expect(realOrderStatusLabel('CLAIMED')).toBe('提交中')
    expect(realOrderStatusLabel('created')).toBe('已创建')
    expect(realOrderStatusLabel('unknown')).toBe('UNKNOWN')
    const rows = realParamsRows(item().preview!.params)
    expect(rows.find(r => r.label === '方向')?.value).toBe('做多')
    expect(rows.find(r => r.label === '杠杆')?.value).toBe('5x')
    expect(rows.find(r => r.label === '首单保证金')?.value).toBe('0.04 U')
    expect(rows.find(r => r.label === '止盈 / 止损')?.value).toBe('2% / 5%')
    expect(realParamsRows(null)).toEqual([])
    expect(normalizeRealOrders(null)).toEqual([])
    expect(normalizeRealOrders({ orders: [{ id: 1 }] })).toHaveLength(1)
    expect(realBatchCounts({ created: [{}, {}], skipped: [item()], failed: [item(), item()] })).toEqual({ created: 2, skipped: 1, failed: 2 })
    expect(realBatchCounts({ createdCount: 3 })).toEqual({ created: 3, skipped: 0, failed: 0 })
    expect(realBatchSummary({ created: [{}], skipped: [], failed: [] })).toBe('已创建 1 笔 · 跳过 0 笔 · 失败 0 笔')
    expect(eligibleCount([item(), item({ eligible: false }), item({ eligible: true })])).toBe(2)
  })
})

describe('RealOrderDialog 与 RealOrderPanel', () => {
  it('确认框必须勾选风险确认后才能提交，并显示参数和阻断原因', async () => {
    const w = mount(RealOrderDialog, { props: { open: true, mode: 'single', items: [item()], status: READY, submitting: false, error: '' } })
    try {
      expect(w.get('[role=dialog]').text()).toContain('真实资金操作')
      expect(w.text()).toContain('0.04 U')
      const confirm = w.findAll('button').find(b => b.text().includes('确认真实开单（1 笔）'))!
      expect(confirm.attributes('disabled')).toBeDefined()
      await w.get('input[type=checkbox]').setValue(true)
      expect(confirm.attributes('disabled')).toBeUndefined()
      await confirm.trigger('click')
      expect(w.emitted('confirm')).toHaveLength(1)
    } finally { w.unmount() }
    const blocked = mount(RealOrderDialog, { props: { open: true, mode: 'single', items: [item({ eligible: false, reasons: ['已有真实机器人'] })], status: READY, submitting: false, error: '' } })
    try {
      expect(blocked.text()).toContain('不能确认：已有真实机器人')
      await blocked.get('input[type=checkbox]').setValue(true)
      expect(blocked.findAll('button').find(b => b.text().includes('确认真实开单'))!.attributes('disabled')).toBeDefined()
    } finally { blocked.unmount() }
  })

  it('状态面板展示门禁与最近记录，批量预览按钮可触发', async () => {
    const w = mount(RealOrderPanel, { props: {
      status: { ...READY, liveAllowed: false, ready: false, blockers: ['REAL_ACCOUNT'] },
      orders: [{ id: 9, signalId: 1, instId: 'BTC-USDT-SWAP', side: 'LONG', status: 'CREATED', algoId: 'algo-1', initOrdAmt: 0.04, notionalUsd: 1.2, error: null, createdAtMs: 1700000000000 }],
      loading: false, busy: false, snapshotId: 8
    } })
    try {
      expect(w.text()).toContain('实盘门禁未通过：REAL_ACCOUNT')
      expect(w.text()).toContain('algo-1')
      expect(w.text()).toContain('已创建')
      await w.findAll('button').find(b => b.text() === '批量真实开单预览')!.trigger('click')
      expect(w.emitted('batch-preview')).toHaveLength(1)
    } finally { w.unmount() }
  })
})

describe('ScreenerView 真实开单入口', () => {
  it('单条：点真实马丁先预览，确认框勾选后才提交 real-take', async () => {
    vi.mocked(apiGet).mockImplementation(async path => {
      if (path === EP.strategyScreenerLatest) return { snapshot: { id: 8, passedCount: 0, rejectedCount: 0 }, rows: [] }
      if (path === EP.strategyScreenerRealStatus) return READY
      if (path === EP.strategyScreenerRealOrders) return { orders: [] }
      return { signals: [sig()] }
    })
    vi.mocked(apiPost).mockImplementation(async (path: string) => {
      if (path === EP.strategyScreenerRealPreview(1)) return { item: item(), status: READY }
      if (path === EP.strategyScreenerRealTake(1)) return { algoId: 'algo-9', instId: 'BTC-USDT-SWAP', notice: '真实马丁已创建 BTC-USDT-SWAP，algoId=algo-9' }
      return {}
    })
    const page = mountPage()
    try {
      await flushPromises()
      expect(page.text()).toContain('真实开单已就绪')
      await page.findAll('button').find(b => b.text() === '真实马丁')!.trigger('click')
      await flushPromises()
      const dialog = page.get('[role=dialog]')
      expect(dialog.text()).toContain('真实马丁开单确认')
      expect(dialog.text()).toContain('0.04 U')
      const confirm = dialog.findAll('button').find(b => b.text().includes('确认真实开单（1 笔）'))!
      expect(confirm.attributes('disabled')).toBeDefined()
      await dialog.get('input[type=checkbox]').setValue(true)
      await confirm.trigger('click')
      await flushPromises()
      expect(apiPost).toHaveBeenCalledWith(EP.strategyScreenerRealTake(1))
      expect(page.find('[role=dialog]').exists()).toBe(false)
    } finally { page.unmount() }
  })

  it('批量：面板打开批量预览，确认后提交 real-batch 并展示汇总', async () => {
    const bad = item({ signalId: 2, instId: 'ETH-USDT-SWAP', eligible: false, reasons: ['同币已有存活机器人'] })
    vi.mocked(apiGet).mockImplementation(async path => {
      if (path === EP.strategyScreenerLatest) return { snapshot: { id: 8, passedCount: 1, rejectedCount: 0 }, rows: [] }
      if (path === EP.strategyScreenerRealStatus) return READY
      if (path === EP.strategyScreenerRealOrders) return { orders: [] }
      return { signals: [sig()] }
    })
    vi.mocked(apiPost).mockImplementation(async (path: string) => {
      if (path === EP.strategyScreenerRealPreviewBatch) return { snapshotId: 8, items: [item(), bad], count: 2, eligibleCount: 1, status: READY }
      if (path === EP.strategyScreenerRealBatch) return { created: [{ signalId: 1, instId: 'BTC-USDT-SWAP', algoId: 'algo-1' }], skipped: [bad], failed: [] }
      return {}
    })
    const page = mountPage()
    try {
      await flushPromises()
      await page.findAll('button').find(b => b.text() === '批量真实开单预览')!.trigger('click')
      await flushPromises()
      const dialog = page.get('[role=dialog]')
      expect(dialog.text()).toContain('批量真实开单预览')
      expect(dialog.text()).toContain('同币已有存活机器人')
      await dialog.get('input[type=checkbox]').setValue(true)
      await dialog.findAll('button').find(b => b.text().includes('确认真实开单（1 笔）'))!.trigger('click')
      await flushPromises()
      expect(apiPost).toHaveBeenCalledWith(EP.strategyScreenerRealBatch, { snapshotId: 8 })
      expect(page.text()).toContain('已创建 1 笔 · 跳过 1 笔 · 失败 0 笔')
    } finally { page.unmount() }
  })

  it('页面开关切换真实开单：确认框取消不发请求，确认后 POST real/enabled 并刷新开关', async () => {
    const disabled: RealStatus = { ...READY, realEnabled: false, ready: false, realEnabledConfigured: false, realEnabledSource: 'CONFIG', confirmPhrase: 'CONFIRM-ENABLE-REAL-ORDER' }
    let status: RealStatus = disabled
    vi.mocked(apiGet).mockImplementation(async path => {
      if (path === EP.strategyScreenerLatest) return { snapshot: { id: 8, passedCount: 0, rejectedCount: 0 }, rows: [] }
      if (path === EP.strategyScreenerRealStatus) return status
      if (path === EP.strategyScreenerRealOrders) return { orders: [] }
      return { signals: [] }
    })
    vi.mocked(apiPost).mockImplementation(async (path: string, body?: any) => {
      if (path === EP.strategyScreenerRealEnabled && body && body.enabled === true) {
        status = { ...READY, realEnabledConfigured: false, realEnabledSource: 'PAGE', updatedBy: 'web', updatedAt: '2026-12-18T01:00:00+08:00' }
        return status
      }
      return {}
    })
    const page = mountPage()
    try {
      const ui = useUiStore()
      const confirm = vi.spyOn(ui, 'confirmDialog').mockResolvedValue(true)
      await flushPromises()
      expect(page.text()).toContain('真实开单未启用')
      const toggle = () => page.get('[role=switch][aria-label="真实开单开关"]')
      expect(toggle().attributes('aria-checked')).toBe('false')
      confirm.mockResolvedValueOnce(false)
      await toggle().trigger('click')
      await flushPromises()
      expect(confirm).toHaveBeenCalledTimes(1)
      expect(apiPost).not.toHaveBeenCalledWith(EP.strategyScreenerRealEnabled, expect.anything())
      expect(toggle().attributes('aria-checked')).toBe('false')
      await toggle().trigger('click')
      await flushPromises()
      expect(confirm).toHaveBeenCalledTimes(2)
      expect(apiPost).toHaveBeenCalledWith(EP.strategyScreenerRealEnabled, { enabled: true, actor: 'web', confirm: 'CONFIRM-ENABLE-REAL-ORDER' })
      expect(page.text()).toContain('真实开单已开启')
      expect(page.text()).toContain('页面手动设置')
      expect(toggle().attributes('aria-checked')).toBe('true')
    } finally { page.unmount() }
  })
})

describe('真实开单开关纯逻辑与面板', () => {
  it('口令默认值、请求体、来源文案与阻断文案', () => {
    expect(realConfirmPhrase(null)).toBe(REAL_ENABLE_CONFIRM)
    expect(realConfirmPhrase({ ...READY, realEnabled: false, confirmPhrase: 'PHRASE-X' })).toBe('PHRASE-X')
    expect(realSwitchBody(true, 'CONFIRM-ENABLE-REAL-ORDER')).toEqual({ enabled: true, actor: 'web', confirm: 'CONFIRM-ENABLE-REAL-ORDER' })
    expect(realSwitchBody(false, 'ignored', 'alice')).toEqual({ enabled: false, actor: 'alice' })
    const pageOff: RealStatus = { ...READY, realEnabled: false, ready: false, realEnabledSource: 'PAGE', realEnabledConfigured: true, updatedBy: 'alice', updatedAt: '2026-12-18T01:00:00+08:00' }
    expect(realSwitchSourceText(pageOff)).toContain('页面手动设置')
    expect(realSwitchSourceText(pageOff)).toContain('alice')
    expect(realSwitchSourceText({ ...READY, realEnabledConfigured: true })).toBe('跟随 yml 默认（okx.strategy.screener.real-enabled=true）')
    expect(realBlockerLines(pageOff)).toContain('真实开单已由页面手动关闭（可在此页重新开启）')
    expect(realBlockerLines({ ...READY, realEnabled: false, ready: false })).toContain('真实开单开关未启用（okx.strategy.screener.real-enabled=false）')
    expect(realBlockerLines({ ...READY, persistError: 'db down' }).some(x => x.includes('持久化异常'))).toBe(true)
  })

  it('面板：开关切换发出 toggle-real-enabled，开启时自动携带确认口令，关闭时不带', async () => {
    const disabled: RealStatus = { ...READY, realEnabled: false, ready: false, realEnabledConfigured: false, realEnabledSource: 'CONFIG', confirmPhrase: 'CONFIRM-ENABLE-REAL-ORDER' }
    const w = mount(RealOrderPanel, { props: { status: disabled, orders: [], loading: false, busy: false, snapshotId: 8 } })
    try {
      const sw = w.get('[role=switch][aria-label="真实开单开关"]')
      expect(sw.attributes('aria-checked')).toBe('false')
      expect(w.text()).toContain('真实开单：已关闭')
      await sw.trigger('click')
      expect(w.emitted('toggle-real-enabled')).toEqual([[true, 'CONFIRM-ENABLE-REAL-ORDER']])
      expect(w.text()).toContain('跟随 yml 默认')
    } finally { w.unmount() }
    const on = mount(RealOrderPanel, { props: { status: READY, orders: [], loading: false, busy: false, snapshotId: 8 } })
    try {
      const sw = on.get('[role=switch][aria-label="真实开单开关"]')
      expect(sw.attributes('aria-checked')).toBe('true')
      await sw.trigger('click')
      expect(on.emitted('toggle-real-enabled')).toEqual([[false, '']])
    } finally { on.unmount() }
  })
})
