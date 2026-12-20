import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

vi.mock('../src/api/client', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiRawGet: vi.fn()
}))

import { apiGet } from '../src/api/client'
import { EP } from '../src/api/endpoints'
import AccountView from '../src/views/AccountView.vue'
import {
  ACC_NA,
  accBool,
  accIssueText,
  accMoney,
  accPct,
  accPnl,
  accQty,
  accTime,
  collectErrors
} from '../src/views/account/acc'

type Mocked = { mockResolvedValue: (v: unknown) => void; mockRejectedValue: (v: unknown) => void; mockImplementation: (f: (p: string, q?: unknown) => unknown) => void }
const mocked = apiGet as unknown as Mocked

const summary = {
  configured: true,
  mode: 'SHADOW',
  credentials: {
    label: 'OkexAlpha',
    apiKey: '3610****f233',
    apiKeyConfigured: true,
    secretKeyConfigured: true,
    passphraseConfigured: true,
    source: 'env:OKX_API_KEY/OKX_SECRET_KEY/OKX_PASSPHRASE'
  },
  account: {
    uid: '57***36',
    mainUid: '57***36',
    acctLv: '2',
    posMode: 'long_short_mode',
    acctStpMode: 'cancel_maker',
    autoLoan: 'false',
    perm: 'read_only,trade',
    kycLv: '3',
    level: 'Lv1'
  },
  ok: true,
  permissionNote: '当前 API Key 只有 read_only + trade 权限。',
  fetchedAt: '2026-11-02T04:30:00Z'
}

const balance = {
  totalEq: '1189.9876',
  isoEq: '0',
  adjEq: '',
  availEq: '',
  mgnRatio: '',
  imr: '',
  mmr: '',
  notionalUsd: '',
  uTime: '1793534041145',
  details: [
    {
      ccy: 'USDT',
      eq: '1189.9876',
      eqUsd: '1189.9876',
      cashBal: '1189.9876',
      availBal: '1189.98',
      availEq: '1189.98',
      frozenBal: '0',
      ordFrozen: '0',
      upl: '13.63',
      uplLiab: '0',
      disEq: '1189.98'
    }
  ],
  ok: true
}

const positions = { instType: 'SWAP', items: [], ok: true }

function mockAccount() {
  mocked.mockImplementation((path: string) => {
    if (path === EP.accountSummary) return Promise.resolve(summary)
    if (path === EP.accountBalance) return Promise.resolve(balance)
    if (path === EP.accountPositions) return Promise.resolve(positions)
    return Promise.reject(new Error('unexpected path ' + path))
  })
}

function mountView() {
  return mount(AccountView, { global: { plugins: [createPinia()] } })
}

it('按正美元折算权益计算有效币种和占比，另列负债、零值及缺失值', async () => {
  const details = [
    { ccy: 'BTC', eq: '0.1', eqUsd: '75' },
    { ccy: 'ETH', eq: '10', eqUsd: '25' },
    { ccy: 'USDC', eqUsd: '-20' },
    { ccy: 'SOL', eqUsd: '0' },
    { ccy: 'XRP', eqUsd: '' }
  ]
  mocked.mockImplementation(async path => {
    if (path === EP.accountBalance) return { totalEq: '80', details }
    return path === EP.accountSummary ? summary : positions
  })
  const w = mountView()
  await flushPromises()
  expect(w.text()).toMatch(/账户总权益\s*80.00 USD/)
  expect(w.text()).toMatch(/有效币种数\s*2/)
  expect(w.text()).toMatch(/永续持仓数\s*0/)
  const distribution = w.get('[aria-label="资产分布"]')
  expect(distribution.text()).toContain('100.00 USD')
  expect(distribution.findAll('button').map(b => b.text())).toEqual([
    expect.stringMatching(/BTC.*75.00%/), expect.stringMatching(/ETH.*25.00%/)
  ])
  expect(distribution.text()).toMatch(/负债.*USDC/)
  expect(distribution.text()).toMatch(/零权益.*SOL/)
  expect(distribution.text()).toMatch(/缺失.*XRP/)
  w.unmount()
})

it('点分布条精确选中币种，可改搜并按折算权益排序，缺值末置', async () => {
  vi.clearAllMocks()
  const details = [{ ccy: 'WBTC', eqUsd: '8' }, { ccy: 'BTC', eqUsd: '100' }, { ccy: 'SOL' }]
  mocked.mockImplementation(async path => path === EP.accountBalance ? { details } : path === EP.accountSummary ? summary : positions)
  const w = mountView()
  await flushPromises()
  const coins = () => w.findAll('#account-balance-table tbody tr').map(r => r.get('td').text())
  await w.get('[aria-label="资产分布"] button').trigger('click')
  expect(coins()).toEqual(['BTC'])
  const search = w.get('input[aria-label="搜索币种"]')
  await search.setValue('bt')
  expect(coins()).toEqual(['BTC', 'WBTC'])
  await search.setValue('')
  await w.get('select[aria-label="余额排序"]').setValue('eqUsd-asc')
  expect(coins()).toEqual(['WBTC', 'BTC', 'SOL'])
  expect(apiGet).toHaveBeenCalledTimes(3)
  w.unmount()
})

it('永续持仓按名义价值排序，支持合约与方向搜索，区分美元、USDT 和币本位盈亏', async () => {
  const items = [
    { instId: 'BTC-USD-SWAP', posSide: 'net', pos: '-3', notionalUsd: '9', upl: '-0.00012' },
    { instId: 'ETH-USDT-SWAP', posSide: 'long', pos: '1', notionalUsd: '120', upl: '0' },
    { instId: 'A-USDC-SWAP', posSide: 'short', pos: '2', notionalUsd: '8', upl: '3.4' }
  ]
  mocked.mockImplementation(async path => path === EP.accountPositions ? { items } : path === EP.accountSummary ? summary : balance)
  const w = mountView()
  await flushPromises()
  const rows = () => w.findAll('#account-positions tbody tr').map(r => r.text())
  expect(w.text()).toMatch(/永续持仓数\s*3/)
  expect(rows()).toEqual([
    expect.stringMatching(/ETH-USDT-SWAP.*多.*120.00 USD.*0.00 USDT/),
    expect.stringMatching(/BTC-USD-SWAP.*空.*9.00 USD.*-0.00012 BTC/),
    expect.stringMatching(/A-USDC-SWAP.*空.*8.00 USD.*\+3.40 USDC/)
  ])
  await w.get('select[aria-label="持仓排序"]').setValue('notionalUsd-asc')
  const search = w.get('input[aria-label="搜索合约或方向"]')
  await search.setValue('空')
  expect(rows()).toEqual([expect.stringContaining('A-USDC'), expect.stringContaining('BTC-USD')])
  await search.setValue('eth')
  expect(rows()).toEqual([expect.stringContaining('ETH-USDT')])
  expect(w.text()).toMatch(/永续持仓数\s*3/)
  w.unmount()
})

it('账户信息默认折叠，收到未掩码的标识也不会把原值写进页面', async () => {
  const sensitive = {
    credentials: { apiKey: 'unmasked-demo-key', secretKey: 'placeholder-demo', passphrase: 'demo-phrase' },
    account: { uid: '1234567', mainUid: '4567890' }
  }
  mocked.mockImplementation(async path => path === EP.accountSummary ? sensitive : path === EP.accountBalance ? balance : positions)
  const w = mountView()
  await flushPromises()
  const info = w.get('details#account-summary')
  expect(info.attributes('open')).toBeUndefined()
  expect(info.get('summary').text()).toContain('凭证与账户')
  expect(info.text()).toContain('apiKey（脱敏）')
  expect(w.html()).not.toMatch(/unmasked-demo-key|placeholder-demo|demo-phrase|1234567|4567890/)
  w.unmount()
})

it('余额刷新超时后保留旧值和上次成功时间，独立重试不会重复提交或被迟到响应覆盖', async () => {
  vi.clearAllMocks()
  vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout'] })
  try {
    vi.setSystemTime(new Date('2026-01-03T11:33:55'))
    mockAccount()
    const w = mountView()
    await flushPromises()
    let late!: (value: unknown) => void
    mocked.mockImplementation(async path => {
      if (path === EP.accountBalance) return new Promise(resolve => { late = resolve })
      return path === EP.accountSummary ? summary : positions
    })
    await w.get('#account-refresh').trigger('click')
    await vi.advanceTimersByTimeAsync(15000)
    expect(w.get('#account-error').text()).toContain('超时')
    expect(w.get('#account-balance').text()).toMatch(/上次成功.*11:33:55/)
    expect(w.text()).toContain('1,189.99 USD')
    mocked.mockResolvedValue({ totalEq: 0, details: [] })
    const retry = w.get('button[aria-label="重试余额"]')
    await Promise.all([retry.trigger('click'), retry.trigger('click')])
    await flushPromises()
    late(balance)
    await flushPromises()
    expect(apiGet).toHaveBeenCalledTimes(7)
    expect(w.find('#account-error').exists()).toBe(false)
    expect(w.text()).toMatch(/账户总权益\s*0.00 USD/)
    expect(w.text()).toContain('无法计算占比')
    w.unmount()
  } finally {
    vi.useRealTimers()
  }
})

it('未配置凭证时首屏说明数据不可用，不把持仓占位数组当成真实空仓', async () => {
  mocked.mockResolvedValue({ configured: false, items: [], notice: '未配置完整凭证' })
  const w = mountView()
  await flushPromises()
  expect(w.get('#account-error').text()).toContain('未配置完整凭证')
  expect(w.text()).toMatch(/永续持仓数\s*—/)
  expect(w.text()).not.toContain('当前无持仓')
  expect(w.text()).not.toContain('正折算权益合计 0.00 USD')
  w.unmount()
})

it('余额次要指标默认折叠，余额表注明折算单位和原币数量', async () => {
  mockAccount()
  const w = mountView()
  await flushPromises()
  const aux = w.get('#account-balance details')
  expect(aux.attributes('open')).toBeUndefined()
  expect(aux.text()).toContain('保证金率')
  expect(w.get('#account-balance-table thead').text()).toMatch(/币种.*折算权益（USD）.*权益（原币）/)
  w.unmount()
})

describe('account 页格式化（legacy §16 1:1）', () => {
  it('金额固定 2 位小数且带千分位，空值显示 —', () => {
    expect(accMoney(1189.9876)).toBe('1,189.99')
    expect(accMoney(100)).toBe('100.00')
    expect(accMoney(0)).toBe('0.00')
    expect(accMoney(null)).toBe(ACC_NA)
    expect(accMoney('')).toBe(ACC_NA)
    expect(accMoney('abc')).toBe('abc')
  })

  it('币数量最多 6 位小数', () => {
    expect(accQty('0.12345678')).toBe('0.123457')
    expect(accQty(0.5)).toBe('0.5')
    expect(accQty(undefined)).toBe(ACC_NA)
  })

  it('比率转百分比 2 位，signed 时正数带 +', () => {
    expect(accPct(0.0158, true)).toBe('+1.58%')
    expect(accPct(-0.0158, true)).toBe('-1.58%')
    expect(accPct(0.0158)).toBe('1.58%')
    expect(accPct(null)).toBe(ACC_NA)
  })

  it('盈亏正绿负红', () => {
    expect(accPnl(13.63)).toBe('<span class="val-pos">+13.63</span>')
    expect(accPnl(-1.5)).toBe('<span class="val-neg">-1.50</span>')
    expect(accPnl(0)).toBe('0.00')
    expect(accPnl(null)).toBe(ACC_NA)
  })

  it('布尔字符串（autoLoan="false"）映射成 是/否', () => {
    expect(accBool('false')).toBe('否')
    expect(accBool(true)).toBe('是')
    expect(accBool(null)).toBe(ACC_NA)
  })

  it('毫秒与 ISO 时间都能显示成本地时间，空值 —', () => {
    expect(accTime(1793534041145)).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/)
    expect(accTime('2026-11-02T04:30:00Z')).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/)
    expect(accTime(null)).toBe(ACC_NA)
    expect(accTime('')).toBe(ACC_NA)
  })

  it('接口 error 汇总成一句话', () => {
    expect(accIssueText({ ok: true })).toBe('')
    expect(accIssueText({ ok: false })).toBe('接口返回 ok=false，未给出 error 详情')
    expect(accIssueText({ error: 'boom' })).toBe('boom')
    expect(accIssueText({ error: { code: 'E1', message: 'm', hint: 'h' } })).toBe('[E1] m 提示：h')
    expect(collectErrors([new Error('a'), 'x', new Error('b')])).toBe('a；b')
  })
})

describe('AccountView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    mockAccount()
  })

  it('挂载即并发请求 summary / balance / positions 三个只读接口', async () => {
    const w = mountView()
    await flushPromises()
    expect(apiGet).toHaveBeenCalledTimes(3)
    expect(apiGet).toHaveBeenCalledWith(EP.accountSummary, undefined, expect.any(AbortSignal))
    expect(apiGet).toHaveBeenCalledWith(EP.accountBalance, undefined, expect.any(AbortSignal))
    expect(apiGet).toHaveBeenCalledWith(EP.accountPositions, { instType: 'SWAP' }, expect.any(AbortSignal))
    w.unmount()
  })

  it('渲染脱敏凭证、账户模式与权限说明（不出现任何真实密钥）', async () => {
    const w = mountView()
    await flushPromises()
    const text = w.text()
    expect(text).toContain('3610****f233')
    expect(text).toContain('57***36')
    expect(text).toContain('read_only,trade')
    expect(text).toContain('long_short_mode')
    expect(text).toContain('当前 API Key 只有 read_only + trade 权限。')
    expect(text).toContain('模式 SHADOW')
    w.unmount()
  })

  it('余额卡渲染 10 项指标与币种明细表，空值显示 —', async () => {
    const w = mountView()
    await flushPromises()
    const text = w.text()
    expect(text).toContain('1,189.99')
    expect(text).toContain('USDT')
    expect(text).toContain('币种数 details')
    expect(w.findAll('#account-balance-table tbody tr').length).toBe(1)
    /* render 返回的 HTML 必须真的经 v-html 落到 DOM（正数绿） */
    expect(w.find('#account-balance-table .val-pos').text()).toBe('+13.63')
    expect(w.text()).toContain('—')
    w.unmount()
  })

  it('交易所无持仓时显示「当前无持仓」', async () => {
    const w = mountView()
    await flushPromises()
    expect(w.find('#account-positions').text()).toContain('当前无持仓')
    w.unmount()
  })

  it('data.ok=false 时卡片显示 error 详情而不是崩溃', async () => {
    mocked.mockImplementation((path: string) => {
      if (path === EP.accountSummary) {
        return Promise.resolve({ ok: false, error: { code: 'AUTH', message: 'API key 无效' } })
      }
      return Promise.resolve({ ok: true, items: [], details: [] })
    })
    const w = mountView()
    await flushPromises()
    expect(w.find('#account-summary').text()).toContain('[AUTH] API key 无效')
    w.unmount()
  })

  it('某个接口失败时顶部汇总告警，其余卡片照常渲染', async () => {
    mocked.mockImplementation((path: string) => {
      if (path === EP.accountBalance) return Promise.reject(new Error('boom'))
      if (path === EP.accountSummary) return Promise.resolve(summary)
      return Promise.resolve(positions)
    })
    const w = mountView()
    await flushPromises()
    expect(w.find('.alert.danger').text()).toContain('部分数据加载失败：boom')
    expect(w.text()).toContain('3610****f233')
    expect(w.find('#account-balance').text()).toContain('余额加载失败：boom')
    w.unmount()
  })
})
