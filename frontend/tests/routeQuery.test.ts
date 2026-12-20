import { describe, expect, it } from 'vitest'
import { defineComponent, h, reactive } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import {
  bindFormQuery,
  useQueryBoolean,
  useQueryNumber,
  useQueryString
} from '../src/composables/useRouteQuery'

async function withRouter(initial = '/') {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/', component: { template: '<div />' } }]
  })
  await router.push(initial)
  await router.isReady()
  return router
}

describe('useRouteQuery', () => {
  it('falls back to a local value when no router is installed', () => {
    let value!: ReturnType<typeof useQueryString>
    const wrapper = mount(defineComponent({
      setup() {
        value = useQueryString('tab', 'all', ['all', 'passed'])
        return () => h('div')
      }
    }))
    expect(value.value).toBe('all')
    value.value = 'passed'
    expect(value.value).toBe('passed')
    wrapper.unmount()
  })

  it('reads valid query values, drops invalid ones and omits defaults', async () => {
    const router = await withRouter('/?tab=passed&limit=abc')
    let tab!: ReturnType<typeof useQueryString<'all' | 'passed'>>
    let limit!: ReturnType<typeof useQueryNumber>
    const wrapper = mount(defineComponent({
      setup() {
        tab = useQueryString<'all' | 'passed'>('tab', 'all', ['all', 'passed'])
        limit = useQueryNumber('limit', 50, { min: 1, max: 100, integer: true })
        return () => h('div')
      }
    }), { global: { plugins: [router] } })
    expect(tab.value).toBe('passed')
    expect(limit.value).toBe(50)
    tab.value = 'all'
    await flushPromises()
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    limit.value = 20
    await flushPromises()
    expect(router.currentRoute.value.query.limit).toBe('20')
    await router.replace('/?tab=bogus&limit=999')
    expect(tab.value).toBe('all')
    expect(limit.value).toBe(50)
    wrapper.unmount()
  })

  it('round-trips booleans and binds a reactive form to the URL', async () => {
    const router = await withRouter('/?channel=SWAP&coinsLimit=100')
    let flag!: ReturnType<typeof useQueryBoolean>
    const form = reactive({ channel: '', q: '', limit: 50 })
    const wrapper = mount(defineComponent({
      setup() {
        flag = useQueryBoolean('onlyPassed', false)
        bindFormQuery(form, {
          channel: { key: 'channel' },
          q: { key: 'q' },
          limit: { key: 'coinsLimit', defaultValue: '50' }
        })
        return () => h('div')
      }
    }), { global: { plugins: [router] } })
    expect(form.channel).toBe('SWAP')
    expect(form.limit).toBe(100)
    form.channel = 'SPOT'
    form.limit = 50
    await flushPromises()
    expect(router.currentRoute.value.query.channel).toBe('SPOT')
    expect(router.currentRoute.value.query.coinsLimit).toBeUndefined()
    flag.value = true
    await flushPromises()
    expect(router.currentRoute.value.query.onlyPassed).toBe('1')
    flag.value = false
    await flushPromises()
    expect(router.currentRoute.value.query.onlyPassed).toBeUndefined()
    wrapper.unmount()
  })
})
