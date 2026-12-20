import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { apiGet } from '../../api/client'
import { EP } from '../../api/endpoints'
import { HEALTH_PAGE_LIMIT, healthChecksInfo } from './logic'
import type { ObjectView, RuleMeta } from './v3'
import type { Snapshot } from './overview'

// 每块数据只有一个可提交的请求。翻页、切窗口会使旧结果失效，同参数的轮询复用在途请求。
function resource<T>(title: string, path: string, initial: T, params?: () => Record<string, unknown>) {
  const data = shallowRef<T>(initial)
  const error = ref('')
  const loading = ref(false)
  const updated = ref(0)
  let key = ''
  let pending: Promise<void> | undefined
  let cancel: (() => void) | undefined
  let revision = 0
  onBeforeUnmount(() => { revision++; cancel?.() })

  function load() {
    const query = params?.()
    const next = JSON.stringify(query || {})
    if (pending && key === next) return pending
    const id = ++revision
    cancel?.()
    if (key !== next) {
      data.value = initial
      updated.value = 0
      error.value = ''
    }
    key = next
    loading.value = true
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout>
    const limit = new Promise<never>((_, reject) => {
      const stop = (reason: string) => {
        reject(new Error(reason))
        controller.abort()
      }
      cancel = () => stop('已切换查询')
      timer = setTimeout(() => stop('请求超时'), 15000)
    })
    const request = apiGet<T>(path, query, controller.signal)
    pending = Promise.race([request, limit]).then(result => {
      if (id !== revision) return
      if (!result || typeof result !== 'object' || Array.isArray(initial) !== Array.isArray(result)) throw Error('响应格式异常')
      data.value = result
      updated.value = Date.now()
      error.value = ''
    }).catch(err => {
      if (id === revision) error.value = err instanceof Error ? err.message : String(err)
    }).finally(() => {
      clearTimeout(timer)
      if (id !== revision) return
      pending = cancel = undefined
      loading.value = false
    })
    return pending
  }
  return { title, data, loading, error, updated, load }
}

export function useHealthData(active: { value: string }) {
  const coinPick = ref(''), botPick = ref(''), verdictRule = ref(''), level = ref('')
  const offset = ref(0), days = ref(30)
  const sources = {
    rules: resource<RuleMeta[]>('规则目录', EP.strategyHealthRules, []),
    coins: resource<ObjectView[]>('币种', EP.strategyHealthCoins, [], () => ({ scope: 'active' })),
    bots: resource<ObjectView[]>('机器人', EP.strategyHealthBots, []),
    system: resource<Snapshot | null>('组合与系统', EP.strategyHealthSystem, null),
    verdicts: resource<any[]>('判定流水', EP.strategyHealthVerdicts, [], () =>
      verdictRule.value ? { limit: 200, rule: verdictRule.value } : { limit: 200 }),
    accuracy: resource<any[]>('规则分析', EP.strategyHealthAccuracy, [], () => ({ days: days.value })),
    latest: resource<any[]>('最近体检', EP.strategyHealthLatest, []),
    checks: resource<any[]>('体检明细', EP.strategyHealthChecks, [], () => ({
      limit: HEALTH_PAGE_LIMIT, offset: offset.value, ...(level.value ? { level: level.value } : {})
    }))
  }
  type Key = keyof typeof sources
  const sections: Record<string, Key[]> = {
    overview: ['coins', 'bots', 'system'], checks: ['latest', 'checks']
  }
  const visible = computed(() => sections[active.value] ?? [active.value as Key])
  const failures = computed(() => (['rules', ...visible.value] as Key[]).flatMap(name => {
    const s = sources[name]
    return s.error.value ? [{ name, title: s.title, error: s.error.value, updated: s.updated.value, busy: s.loading.value }] : []
  }))
  async function load(name: Key) {
    const s = sources[name]
    await s.load()
    if (name === 'coins' && !coinPick.value) coinPick.value = sources.coins.data.value[0]?.objectId || ''
    if (name === 'bots' && !botPick.value) botPick.value = sources.bots.data.value[0]?.objectId || ''
  }
  function loadTab() { return Promise.all(visible.value.map(load)) }
  const checksInfoText = computed(() => healthChecksInfo(offset.value, sources.checks.data.value.length))
  return { sources, failures, load, loadTab, checksInfoText, coinPick, botPick, verdictRule, level, offset, days }
}
