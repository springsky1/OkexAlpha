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
