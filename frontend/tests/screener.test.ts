/* 选币筛选页纯逻辑：原因码中文、因子拆解、TTL 与采纳开关（不碰 DOM，与页面共用同一份实现） */
import { describe, expect, it } from 'vitest'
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