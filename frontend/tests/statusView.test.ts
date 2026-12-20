import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

vi.mock('../src/api/client', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiRawGet: vi.fn()
}))

import { apiGet } from '../src/api/client'
import StatusView from '../src/views/StatusView.vue'

const payload = {
  rows: { instruments: 4908, coins: 478, klines: 129077924 },
  instrumentsByType: [{ inst_type: 'SWAP', cnt: 532 }],
  backfillJobs: [{ data_type: 'KLINE', status: 'DONE', jobs: 17 }],
  cursors: { 'option_family:BTC-USD': 1793509629843 }
}

function mountView() {
  return mount(StatusView, { global: { plugins: [createPinia()] } })
}

describe('StatusView', () => {
  beforeEach(() => {
    vi.mocked(apiGet).mockReset()
    setActivePinia(createPinia())
    ;(apiGet as unknown as { mockResolvedValue: (v: unknown) => void }).mockResolvedValue(payload)
  })

  it('挂载即请求 sync/status（不能等轮询首跳）', async () => {
    const w = mountView()
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith('/api/v1/sync/status')
    w.unmount()
  })

  it('数据回来后各表行数 kv-grid 渲染，不再是 loading', async () => {
    const w = mountView()
    await flushPromises()
    await flushPromises()
    const text = w.text()
    expect(text).toContain('4,908')
    expect(text).toContain('129,077,924')
    expect(w.findAll('.state .spinner').length).toBe(0)
    w.unmount()
  })

  it('显示最近成功刷新时间、状态总数和按数据类型筛选的失败入口，刷新失败不丢结果', async () => {
    vi.mocked(apiGet).mockResolvedValueOnce({
      ...payload,
      backfillJobs: [
        { data_type: 'KLINE', status: 'FAILED', jobs: 2 },
        { dataType: 'FUNDING_RATE', status: 'FAILED', jobs: 3 },
        ...payload.backfillJobs
      ]
    }).mockRejectedValueOnce(new Error('慢查询'))
    const w = mountView()
    await flushPromises()
    expect(w.text()).toMatch(/最近成功刷新.*\d\d:\d\d:\d\d/)
    expect(w.text()).toMatch(/失败\s*5/)
    expect(w.findAll('a').map(a => a.attributes('href'))).toEqual(expect.arrayContaining([
      '#/jobs?status=FAILED&dataType=KLINE', '#/jobs?status=FAILED&dataType=FUNDING_RATE'
    ]))
    expect(w.get('details').text()).toContain('instruments')
    expect(w.text()).toContain('SWAP')
    const refreshed = w.get('time').text()
    await w.get('.page-actions button').trigger('click')
    await flushPromises()
    expect(w.text()).toContain('慢查询')
    expect(w.get('time').text()).toBe(refreshed)
    expect(w.text()).toContain('option_family:BTC-USD')
    w.unmount()
  })

  it('关闭轮询后不再请求，重新开启后每五秒刷新，慢请求不重叠', async () => {
    vi.useFakeTimers()
    const w = mountView()
    try {
      await flushPromises()
      const toggle = w.get('input[type=checkbox]')
      await toggle.setValue(false)
      await vi.advanceTimersByTimeAsync(5000)
      expect(apiGet).toHaveBeenCalledTimes(1)
      vi.mocked(apiGet).mockReturnValueOnce(new Promise(() => {}))
      await toggle.setValue(true)
      await vi.advanceTimersByTimeAsync(15000)
      expect(apiGet).toHaveBeenCalledTimes(2)
    } finally {
      w.unmount()
      vi.useRealTimers()
    }
  })

  it('接口失败时显示错误提示', async () => {
    ;(apiGet as unknown as { mockRejectedValue: (v: unknown) => void }).mockRejectedValue(new Error('boom'))
    const w = mountView()
    await flushPromises()
    expect(w.text()).toContain('加载运行状态失败：boom')
    w.unmount()
  })
})
