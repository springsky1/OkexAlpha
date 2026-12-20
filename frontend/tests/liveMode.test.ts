import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import LiveView from '../src/views/LiveView.vue'
import {
  MODE_REAL_CONFIRM,
  TRADING_MODES,
  isTradingMode,
  modeConfirmHtml,
  modeSwitchBody,
  modeSwitchError,
  modeView
} from '../src/views/live/logic'
import { apiGet, apiPost } from '../src/api/client'
import { EP } from '../src/api/endpoints'

vi.mock('../src/api/client', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiRawGet: vi.fn()
}))

const toast = vi.fn()
const confirmDialog = vi.fn()
vi.mock('../src/stores/ui', () => ({
  useUiStore: () => ({ toast, confirmDialog })
}))

const status = {
  effective: 'DEMO',
  configured: 'SHADOW',
  override: 'DEMO',
  source: 'PAGE',
  allowed: ['SHADOW', 'DEMO', 'REAL'],
  tradingEnabled: false,
  realReady: false,
  confirmPhrase: 'CONFIRM-REAL-TRADING',
  updatedAt: '2026-11-14T06:00:00Z',
  updatedBy: 'alice',
  note: '覆盖 yml 默认 SHADOW'
}

describe('live/logic 交易模式开关', () => {
  it('isTradingMode 只认三个大写模式', () => {
    expect(TRADING_MODES).toEqual(['SHADOW', 'DEMO', 'REAL'])
    for (const m of TRADING_MODES) expect(isTradingMode(m)).toBe(true)
    expect(isTradingMode('demo')).toBe(false)
    expect(isTradingMode('LIVE')).toBe(false)
    expect(isTradingMode(null)).toBe(false)
  })

  it('modeView 展示覆盖值、来源与审计信息', () => {
    const v = modeView(status)
    expect(v.effective).toBe('DEMO')
    expect(v.configured).toBe('SHADOW')
    expect(v.override).toBe('DEMO')
    expect(v.hasOverride).toBe(true)
    expect(v.source).toBe('页面覆盖')
    expect(v.enabled).toBe(false)
    expect(v.updated).toContain('由 alice 设置')
    expect(v.updated).toContain('2026-11-14T06:00:00Z')
    // 总开关关闭必须提示：即使 REAL 也不会真正下单
    expect(v.warning).toContain('trading.enabled=false')
  })

  it('modeView 无覆盖值回落 yml 默认，字段缺失不抛错', () => {
    const v = modeView({ effective: 'SHADOW', configured: 'SHADOW', override: null, source: 'CONFIG', tradingEnabled: true })
    expect(v.override).toBe('—')
    expect(v.hasOverride).toBe(false)
    expect(v.source).toBe('yml 默认')
    expect(v.warning).toBe('')
    const empty = modeView(null)
    expect(empty.effective).toBe('—')
    expect(empty.configured).toBe('—')
    expect(empty.updated).toBe('')
    expect(modeView([1, 2]).effective).toBe('—')
  })

  it('modeView 覆盖值与 yml 不同、持久化失败都进 warning', () => {
    const v = modeView({ ...status, persistError: 'db down' })
    expect(v.warning).toContain('页面覆盖 DEMO 与 yml 默认 SHADOW 不同')
    expect(v.warning).toContain('持久化读取失败：db down')
  })

  it('modeSwitchError 要求 REAL 带确认口令', () => {
    expect(modeSwitchError('SHADOW', '')).toBe('')
    expect(modeSwitchError('DEMO', '')).toBe('')
    expect(modeSwitchError('REAL', '')).toContain(MODE_REAL_CONFIRM)
    expect(modeSwitchError('REAL', ' confirm-real-trading ')).toContain(MODE_REAL_CONFIRM)
    expect(modeSwitchError('REAL', 'CONFIRM-REAL-TRADING')).toBe('')
    expect(modeSwitchError('REAL', '  CONFIRM-REAL-TRADING  ')).toBe('')
    expect(modeSwitchError('LIVE', '')).toBe('目标模式必须是 SHADOW / DEMO / REAL')
  })

  it('modeSwitchBody 非 REAL 不带 confirm，actor 空值回落 web', () => {
    expect(modeSwitchBody('DEMO', '  ', '')).toEqual({ mode: 'DEMO', actor: 'web' })
    expect(modeSwitchBody('REAL', 'alice', ' CONFIRM-REAL-TRADING ')).toEqual({
      mode: 'REAL',
      actor: 'alice',
      confirm: 'CONFIRM-REAL-TRADING'
    })
  })

  it('modeConfirmHtml 列出目标与覆盖语义，REAL 额外提示口令与总开关', () => {
    const demo = modeConfirmHtml('DEMO', modeView(status))
    expect(demo).toContain('DEMO')
    expect(demo).toContain('okx_runtime_setting')
    expect(demo).not.toContain('二次确认口令')
    const real = modeConfirmHtml('REAL', modeView(status))
    expect(real).toContain('trading.enabled=false')
  })
})

describe('LiveView 交易模式卡片', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    confirmDialog.mockResolvedValue(true)
    vi.mocked(apiGet).mockImplementation((path: string) => {
      if (path === EP.strategyLiveGate) {
        return Promise.resolve({ mode: 'DEMO', liveAllowed: false, blockers: [], checks: [], caps: {} } as never)
      }
      if (path === EP.strategyLiveMode) return Promise.resolve(status as never)
      if (path === EP.strategyLiveAccount) return Promise.resolve({ configured: false } as never)
      return Promise.resolve([] as never)
    })
  })

  it('DEMO 首屏按接口展示生效模式、总开关和门禁结论', async () => {
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const summary = w.get('[aria-label="实盘状态"]').text()
    expect(summary).toContain('DEMO')
    expect(summary).not.toContain('SHADOW')
    expect(summary).toContain('关闭')
    expect(summary).toContain('阻断')
    w.unmount()
  })

  const allowedGate = { mode: 'REAL', liveAllowed: true, blockers: [], checks: [], caps: { maxPositions: 0 } }
  const enabledMode = { ...status, effective: 'REAL', override: 'REAL', tradingEnabled: true, realReady: true }

  it('门禁刷新失败，旧值和时间保留，不能据此放行，仅重试门禁', async () => {
    let failed = false
    vi.mocked(apiGet).mockImplementation(async path => {
      if (path === EP.strategyLiveGate && failed) throw new Error('门禁超时')
      return (path === EP.strategyLiveGate ? allowedGate : path === EP.strategyLiveMode ? enabledMode : {}) as never
    })
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const summary = w.get('[aria-label="实盘状态"]')
    expect(summary.text()).toContain('放行 ALLOW')
    failed = true
    await w.get('.page-actions button').trigger('click')
    await flushPromises()
    expect(summary.text()).not.toContain('ALLOW')
    expect(summary.text()).toContain('待核实')
    expect(summary.text()).toMatch(/上次成功.*\d{2}:\d{2}/)
    expect(w.text()).toContain('最大持仓数')
    await w.get('input.inst-input').setValue('BTC-USDT-SWAP')
    await w.get('form').trigger('submit')
    await flushPromises()
    expect(confirmDialog).not.toHaveBeenCalled()
    expect(apiPost).not.toHaveBeenCalled()
    failed = false
    vi.mocked(apiGet).mockClear()
    await w.get('button[aria-label="重试门禁"]').trigger('click')
    await flushPromises()
    expect(apiGet).toHaveBeenCalledTimes(1)
    expect(summary.text()).toContain('放行 ALLOW')
    w.unmount()
  })

  it.each([
    ['缺总开关', { ...enabledMode, tradingEnabled: undefined }, allowedGate],
    ['缺门禁状态', enabledMode, { ...allowedGate, liveAllowed: undefined }],
    ['模式不一致', status, allowedGate],
    ['矛盾阻断项', enabledMode, { ...allowedGate, blockers: ['MODE: 未通过'] }],
    ['错误类型', enabledMode, { ...allowedGate, liveAllowed: 'false' }]
  ])('%s 时不得视为放行', async (_, mode, gate) => {
    vi.mocked(apiGet).mockImplementation(async path => (path === EP.strategyLiveMode ? mode : path === EP.strategyLiveGate ? gate : {}) as never)
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const summary = w.get('[aria-label="实盘状态"]')
    expect(summary.text()).toContain('待核实')
    expect(summary.text()).not.toContain('ALLOW')
    expect(w.get('button[type=submit]').attributes('disabled')).toBeDefined()
    w.unmount()
  })

  it.each(['模式', '恢复', '下单'])('%s 确认过程中连续点击只弹一次，取消后不提交', async action => {
    let answer!: (ok: boolean) => void
    const pending = new Promise<boolean>(resolve => { answer = resolve })
    confirmDialog.mockReturnValue(pending)
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('input.inst-input').setValue('BTC-USDT-SWAP')
    const fire = () => action === '下单' ? w.get('form').trigger('submit')
      : w.get(action === '模式' ? 'button[data-mode=SHADOW]' : '.btn-group button:last-of-type').trigger('click')
    await Promise.all([fire(), fire()])
    answer(false)
    await flushPromises()
    expect(confirmDialog).toHaveBeenCalledTimes(1)
    expect(apiPost).not.toHaveBeenCalled()
    w.unmount()
  })

  it('下单确认时门禁由放行变为阻断，原确认失效', async () => {
    let answer!: (ok: boolean) => void
    const pending = new Promise<boolean>(resolve => { answer = resolve })
    confirmDialog.mockReturnValue(pending)
    let blocked = false
    vi.mocked(apiGet).mockImplementation(async path => (path === EP.strategyLiveMode ? enabledMode :
      path === EP.strategyLiveGate ? { ...allowedGate, liveAllowed: !blocked } : {}) as never)
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('input.inst-input').setValue('BTC-USDT-SWAP')
    await w.get('form').trigger('submit')
    expect(confirmDialog).toHaveBeenCalledOnce()
    blocked = true
    await w.get('.page-actions button').trigger('click')
    await flushPromises()
    answer(true)
    await flushPromises()
    expect(apiPost).not.toHaveBeenCalled()
    w.unmount()
  })

  it('切换、恢复默认与受控下单分区，恢复区标出目标默认值', async () => {
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(w.get('[aria-label="切换交易模式"]').find('[data-mode=REAL]').exists()).toBe(true)
    const reset = w.get('[aria-label="恢复默认"]')
    expect(reset.text()).toContain('SHADOW')
    expect(reset.get('button').text()).toContain('恢复 yml 默认')
    expect(w.get('form[aria-label="受控下单"]').text()).toContain('阻断')
    w.unmount()
  })

  it('模式写请求失败后不得继续显示之前的放行，禁止自动重试写入', async () => {
    vi.mocked(apiGet).mockImplementation(async path => (path === EP.strategyLiveMode ? enabledMode : allowedGate) as never)
    vi.mocked(apiPost).mockRejectedValueOnce(new Error('请求超时'))
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('[data-mode=SHADOW]').trigger('click')
    await flushPromises()
    const summary = w.get('[aria-label="实盘状态"]')
    expect(summary.text()).toContain('待核实')
    expect(summary.text()).not.toContain('ALLOW')
    expect(apiPost).toHaveBeenCalledOnce()
    w.unmount()
  })

  it('DEMO 放行时确认框明确模拟盘且连续提交只发一次', async () => {
    vi.mocked(apiGet).mockImplementation(async path => (path === EP.strategyLiveMode ? { ...status, tradingEnabled: true } : { ...allowedGate, mode: 'DEMO' }) as never)
    vi.mocked(apiPost).mockResolvedValueOnce({} as never)
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('input.inst-input').setValue('BTC-USDT-SWAP')
    await Promise.all([w.get('form').trigger('submit'), w.get('form').trigger('submit')])
    await flushPromises()
    expect(confirmDialog.mock.calls[0][1]).toContain('DEMO 模拟盘')
    expect(apiPost).toHaveBeenCalledOnce()
    w.unmount()
  })

  it('展示生效/默认/覆盖/总开关，当前模式按钮禁用', async () => {
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const text = w.text()
    expect(text).toContain('交易模式开关')
    expect(text).toContain('yml 默认 configured')
    expect(text).toContain('DEMO')
    expect(text).toContain('SHADOW')
    expect(text).toContain('页面覆盖')
    const demoBtn = w.find('button[data-mode="DEMO"]')
    expect(demoBtn.attributes('disabled')).toBeDefined()
    expect(w.find('button[data-mode="SHADOW"]').attributes('disabled')).toBeUndefined()
    w.unmount()
  })

  it('点 SHADOW 走二次确认并提交 mode/actor', async () => {
    vi.mocked(apiPost).mockResolvedValue({ ...status, effective: 'SHADOW', override: 'SHADOW' } as never)
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.find('button[data-mode="SHADOW"]').trigger('click')
    await flushPromises()
    expect(confirmDialog).toHaveBeenCalled()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyLiveMode, { mode: 'SHADOW', actor: 'web' })
    expect(toast).toHaveBeenCalledWith('交易模式已切到 SHADOW', 'ok')
    w.unmount()
  })

  it('切 REAL 缺口令本地拦截，不发请求', async () => {
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.find('button[data-mode="REAL"]').trigger('click')
    await flushPromises()
    expect(toast).toHaveBeenCalledWith(expect.stringContaining(MODE_REAL_CONFIRM), 'err')
    expect(apiPost).not.toHaveBeenCalled()
    w.unmount()
  })

  it('切 REAL 填对口径则提交带 confirm，并提示总开关仍关闭', async () => {
    vi.mocked(apiPost).mockResolvedValue({ ...status, effective: 'REAL', override: 'REAL' } as never)
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.find('#live-mode-confirm').setValue(MODE_REAL_CONFIRM)
    await w.find('button[data-mode="REAL"]').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyLiveMode, {
      mode: 'REAL',
      actor: 'web',
      confirm: MODE_REAL_CONFIRM
    })
    expect(toast).toHaveBeenCalledWith(expect.stringContaining('trading.enabled=false'), 'info')
    w.unmount()
  })

  it('恢复默认带 actor 查询参数，确认框取消则不发请求', async () => {
    const w = mount(LiveView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    confirmDialog.mockResolvedValueOnce(false)
    await w.find('.btn-group button:last-of-type').trigger('click')
    await flushPromises()
    expect(apiPost).not.toHaveBeenCalled()
    confirmDialog.mockResolvedValueOnce(true)
    vi.mocked(apiPost).mockResolvedValue({ ...status, override: null, effective: 'SHADOW', source: 'CONFIG' } as never)
    await w.find('#live-mode-actor').setValue('bob')
    await w.find('.btn-group button:last-of-type').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyLiveModeReset + '?actor=bob')
    w.unmount()
  })
})
