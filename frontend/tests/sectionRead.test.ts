import { afterEach, expect, it, vi } from 'vitest'
import { effectScope } from 'vue'
import { mount } from '@vue/test-utils'
import MetricStrip from '../src/components/MetricStrip.vue'
import { useSectionRead } from '../src/composables/useSectionRead'

afterEach(() => { vi.useRealTimers() })

it('保留零值，只有可操作的摘要触发下钻', async () => {
  const w = mount(MetricStrip, { props: { items: [
    { label: '运行中', value: 0, action: 'running' }, { label: '权益', value: '—', hint: '缺少数据' }
  ] } })
  expect(w.findAll('button')).toHaveLength(1)
  expect(w.get('button').text()).toContain('0')
  expect(w.text()).toContain('缺少数据')
  await w.get('button').trigger('click')
  expect(w.emitted('select')).toEqual([['running']])
  w.unmount()
})

it('合并相同读取请求，切换对象取消旧请求并丢弃迟到结果', async () => {
  const scope = effectScope()
  const s = scope.run(() => useSectionRead<number>())!
  let finish!: (n: number) => void
  const fetcher = vi.fn((_signal: AbortSignal) => new Promise<number>(resolve => { finish = resolve }))
  const first = s.load('A', fetcher)
  const duplicate = s.load('A', fetcher)
  expect(fetcher).toHaveBeenCalledTimes(1)
  expect(await s.load('B', async () => 2)).toBe(true)
  expect(fetcher.mock.calls[0][0].aborted).toBe(true)
  finish(9)
  expect(await Promise.all([first, duplicate])).toEqual([false, false])
  expect(s.data.value).toBe(2)
  scope.stop()
})

it('超时保留同一对象的最后成功时间和值，切换时清除，卸载时取消', async () => {
  vi.useFakeTimers()
  const scope = effectScope()
  const s = scope.run(() => useSectionRead<number>())!
  await s.load('A', async () => 0)
  const saved = s.updated.value
  const hang = () => new Promise<number>(() => {})
  const pending = s.load('A', hang)
  await vi.advanceTimersByTimeAsync(15000)
  expect(await pending).toBe(false)
  expect(s.error.value).toContain('超时')
  expect(s.data.value).toBe(0)
  expect(s.updated.value).toBe(saved)
  const other = s.load('B', hang)
  expect(s.data.value).toBeNull()
  expect(s.updated.value).toBe(0)
  scope.stop()
  expect(await other).toBe(false)
  expect(vi.getTimerCount()).toBe(0)
})

it('可以按调用方指定更长的超时时间', async () => {
  vi.useFakeTimers()
  const scope = effectScope()
  const s = scope.run(() => useSectionRead<number>(30_000))!
  const pending = s.load('A', () => new Promise<number>(() => {}))
  await vi.advanceTimersByTimeAsync(15_001)
  expect(s.loading.value).toBe(true)
  expect(s.error.value).toBe('')
  await vi.advanceTimersByTimeAsync(15_000)
  expect(await pending).toBe(false)
  expect(s.error.value).toContain('超时')
  scope.stop()
})
