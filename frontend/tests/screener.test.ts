import { describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import ScreenerView from '../src/views/ScreenerView.vue'
import { apiGet, apiPost } from '../src/api/client'
import { EP } from '../src/api/endpoints'
import {
  factorRows,
  labelOfReject,
  rawScoreText,
  runSummary,
  signalBadge,
  takeEnabled,
  ttlLeftMs,
  ttlText,
  weightsText,
  type SignalRow
} from '../src/views/screener/logic'

function sig(patch: Partial<SignalRow>): SignalRow {
  const base: SignalRow = {
    id: 1,
    snapshotId: 7,
    instId: 'BTC-USDT-SWAP',
    side: 'LONG',
    rule: 'ALWAYS_IN',
    score: 82.5,
    rank: 1,
    priceAtSignal: 61000,
    signalTsMs: 1_700_000_000_000,
    ttlMs: 900_000,
    status: 'PENDING',
    rejectReason: null,
    shadowPositionId: null
  }
  return Object.assign({}, base, patch)
}

const NOW = 1_700_000_000_000

vi.mock('../src/api/client', () => ({ apiGet: vi.fn(), apiPost: vi.fn() }))

it('本轮按快照统计，已加载原因按合约去重，点原因和合约直达因子', async () => {
  const components = { spread: { raw: 0, pctl: 83, weight: 0.2, contribution: 16.6 } }
  const rejected = { instId: 'SOL', passed: false, rejectCode: 'TOO_ILLIQUID', components }
  vi.mocked(apiGet).mockImplementation(async path => path === EP.strategyScreenerLatest ? {
    snapshot: { id: 7, universeSize: 10, passedCount: 1, rejectedCount: 3 },
    rows: [{ instId: 'BTC', passed: true }, rejected, rejected,
      { ...rejected, rejectCode: 'LIMIT' }, { ...rejected, instId: 'ETH', rejectCode: 'LIMIT' }]
  } : { signals: [sig({})] })
  const page = mount(ScreenerView)
  try {
    await flushPromises()
    expect(page.findAll('button').find(b => b.text().includes('本轮已评估'))!.get('strong').text()).toBe('4')
    expect(page.text()).toContain('25%')
    expect(page.text()).toContain('已加载 3')
    const reason = page.findAll('button').find(b => b.text().includes('流动性分层太差'))!
    expect(reason.text()).toContain('1')
    await reason.trigger('click')
    const list = page.get('[aria-label="合约清单"]')
    expect(list.findAll('tbody tr')).toHaveLength(1)
    await list.findAll('button').find(b => b.text() === 'SOL')!.trigger('click')
    const factors = page.get('[aria-label="因子详情"]')
    expect(factors.findAll('tbody tr')).toHaveLength(5)
    expect(factors.text()).toContain('16.6')
    await factors.trigger('keydown.esc')
    expect(page.find('[aria-label="因子详情"]').exists()).toBe(false)
    expect(apiPost).not.toHaveBeenCalled()
  } finally { page.unmount() }
})

it('最近信号独立分组，仅未过期的待处理可采纳，连续点击只写一次影子账本', async () => {
  const signals = [sig({ signalTsMs: Date.now() }), sig({ id: 2 }), sig({ id: 3, status: 'TAKEN' })]
  vi.mocked(apiGet).mockImplementation(async path => path === EP.strategyScreenerLatest
    ? { snapshot: { id: 8, passedCount: 0, rejectedCount: 0 }, rows: [] } : { signals })
  vi.mocked(apiPost).mockResolvedValue({ position: { id: 123 } })
  const page = mount(ScreenerView)
  try {
    await flushPromises()
    expect(page.text()).toContain('无样本')
    const panel = page.get('[aria-label="最近信号"]')
    expect(panel.text()).toContain('写入影子账本')
    await panel.findAll('button').find(b => b.text().includes('待采纳'))!.trigger('click')
    expect(panel.findAll('tbody tr')).toHaveLength(1)
    expect(apiPost).not.toHaveBeenCalled()
    const take = panel.get('tbody button')
    await Promise.all([take.trigger('click'), take.trigger('click')])
    await flushPromises()
    expect(apiPost).toHaveBeenCalledTimes(1)
    expect(apiPost).toHaveBeenCalledWith(EP.strategyScreenerTake(1))
    // 写成功后的旧快照仍返回 PENDING，也不能再次采纳同一信号。
    expect(panel.findAll('tbody tr')).toHaveLength(0)
    await panel.findAll('button').find(b => b.text().includes('已采纳'))!.trigger('click')
    expect(panel.findAll('tbody tr')).toHaveLength(2)
    vi.mocked(apiGet).mockRejectedValue(new Error('超时'))
    await page.findAll('button').find(b => b.text() === '刷新')!.trigger('click')
    await flushPromises()
    expect(panel.text()).toContain('上次成功')
    expect(panel.text()).toContain('BTC-USDT-SWAP')
  } finally { page.unmount() }
})

describe('原因码', () => {
  it('已知原因码翻成中文，未知码原样返回', () => {
    expect(labelOfReject('TOO_ILLIQUID')).toBe('流动性分层太差')
    expect(labelOfReject('SOMETHING_NEW')).toBe('SOMETHING_NEW')
  })

  it('空值返回占位符而不是 null', () => {
    expect(labelOfReject(null)).toBe('-')
    expect(labelOfReject(undefined)).toBe('-')
    expect(labelOfReject('')).toBe('-')
  })
})

describe('因子拆解', () => {
  it('五个因子按固定顺序摊开，缺数据的标 missing 且 raw 为占位符', () => {
    const rows = factorRows({
      turnover: { raw: 12345678, pctl: 0.91, weight: 0.35, contribution: 0.3185 },
      spread: { raw: 1.2, pctl: 0.77, weight: -0.2, contribution: -0.154 }
    })
    expect(rows.map((r) => r.key)).toEqual(['turnover', 'spread', 'exitImpact', 'sigma', 'bounce'])
    expect(rows[0].missing).toBe(false)
    expect(rows[0].weight).toBe('0.35')
    expect(rows[2].missing).toBe(true)
    expect(rows[2].raw).toBe('-')
  })

  it('null:true 的因子也算缺数据', () => {
    const rows = factorRows({ sigma: { raw: null, pctl: null, contribution: 0, null: true } })
    const sigma = rows.filter((r) => r.key === 'sigma')[0]
    expect(sigma.missing).toBe(true)
  })

  it('components 为空对象或非对象时不抛错', () => {
    expect(factorRows(null).length).toBe(5)
    expect(factorRows(undefined)[0].missing).toBe(true)
    expect(rawScoreText(null)).toContain('raw -')
  })

  it('归一文案带 raw 与 normalized', () => {
    expect(rawScoreText({ rawScore: 12.3, normalizedScore: 88 })).toBe('raw 12.3 → 归一 88')
  })
})

describe('信号 TTL', () => {
  it('剩余毫秒按 signalTs + ttl - now 算', () => {
    expect(ttlLeftMs(sig({}), NOW + 60_000)).toBe(840_000)
  })

  it('PENDING 未过期显示剩余时长', () => {
    expect(ttlText(sig({}), NOW + 300_000)).toBe('剩 10m 0s')
    expect(ttlText(sig({}), NOW + 870_000)).toBe('剩 30s')
  })

  it('PENDING 已过期显示已过期，其他状态显示占位符', () => {
    expect(ttlText(sig({}), NOW + 900_001)).toBe('已过期')
    expect(ttlText(sig({ status: 'TAKEN' }), NOW)).toBe('-')
  })

  it('只有 PENDING 且未过期才能采纳', () => {
    expect(takeEnabled(sig({}), NOW)).toBe(true)
    expect(takeEnabled(sig({}), NOW + 900_001)).toBe(false)
    expect(takeEnabled(sig({ status: 'TAKEN' }), NOW)).toBe(false)
    expect(takeEnabled(sig({ status: 'EXPIRED' }), NOW)).toBe(false)
  })

  it('状态徽章给出中文并保留 data-status 供配色', () => {
    expect(signalBadge('PENDING')).toContain('待采纳')
    expect(signalBadge('TAKEN')).toContain('data-status="TAKEN"')
    expect(signalBadge(null)).toContain('UNKNOWN')
  })
})

describe('快照概览', () => {
  it('没有快照时给出明确文案', () => {
    expect(runSummary(null)).toBe('还没有快照')
  })

  it('有权重时按固定顺序拼一行', () => {
    const line = weightsText({ turnover: 0.35, spread: -0.2, exitImpact: -0.2, sigma: 0.15, bounce: -0.1 })
    expect(line).toBe('turnover=0.35 · spread=-0.2 · exitImpact=-0.2 · sigma=0.15 · bounce=-0.1')
    expect(weightsText(null)).toBe('-')
  })
})
