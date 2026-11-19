/* 自动寻优卡片的会话状态：配置读取/保存、立即运行、运行记录与「是否已保存」比较。
   卡片只读这个 reactive 对象；轮询只在有任务在跑时开启，避免空转。 */
import { computed, reactive, type ComputedRef } from 'vue'
import { apiGet, apiPost } from '../../api/client'
import { EP } from '../../api/endpoints'
import { useUiStore } from '../../stores/ui'
import {
  apBuildPayload,
  apErrText,
  apNormalizeConfig,
  type AutopilotConfig,
  type AutopilotRun,
  type AutopilotStatus
} from './autopilotLogic'

export const AP_RUN_LIMIT = 5
export const AP_POLL_MS = 5000

function formKey(config: AutopilotConfig): string {
  return JSON.stringify([
    config.enabled,
    config.intervalDays,
    config.runAt,
    config.bar,
    config.coinLimit,
    config.combos,
    config.autoPromote,
    config.autoShadow,
    config.autoReal,
    config.orderType,
    config.maxRealOrders
  ])
}

export interface ApSession {
  state: {
    config: AutopilotConfig
    serverKey: string
    status: AutopilotStatus | null
    runs: AutopilotRun[]
    loading: boolean
    saving: boolean
    running: boolean
    runsLoading: boolean
    error: string
    runsError: string
    loaded: boolean
  }
  dirty: ComputedRef<boolean>
  active: ComputedRef<boolean>
  load: (silent?: boolean) => Promise<void>
  loadRuns: (silent?: boolean) => Promise<void>
  save: () => Promise<boolean>
  runNow: () => Promise<boolean>
  reset: () => void
}

export function createApSession(): ApSession {
  const ui = useUiStore()

  const state = reactive({
    config: apNormalizeConfig(null),
    serverKey: formKey(apNormalizeConfig(null)),
    status: null as AutopilotStatus | null,
    runs: [] as AutopilotRun[],
    loading: false,
    saving: false,
    running: false,
    runsLoading: false,
    error: '',
    runsError: '',
    loaded: false
  })

  const dirty = computed(function () {
    return formKey(state.config) !== state.serverKey
  })

  const active = computed(function () {
    return Boolean(state.status && (state.status.running || state.status.backtestRunning))
  })

  function applyStatus(status: AutopilotStatus | null): void {
    state.status = status
    if (!status) return
    const server = apNormalizeConfig(status.config)
    // 先取旧 dirty（此时 serverKey 还是旧值），否则更新 serverKey 会把 dirty 算成 true 而挡住覆盖
    const hadEdits = dirty.value
    state.serverKey = formKey(server)
    if (hadEdits) {
      state.config.updatedBy = server.updatedBy
      state.config.updatedAt = server.updatedAt
    } else {
      state.config = server
    }
  }

  async function load(silent?: boolean): Promise<void> {
    if (!silent) state.loading = true
    try {
      const data = await apiGet<AutopilotStatus>(EP.strategyAutopilot)
      applyStatus(data && typeof data === 'object' ? data : null)
      state.error = ''
      state.loaded = true
    } catch (err) {
      state.error = '自动寻优状态加载失败：' + apErrText(err)
    } finally {
      state.loading = false
    }
  }

  async function loadRuns(silent?: boolean): Promise<void> {
    if (!silent) state.runsLoading = true
    try {
      const data = await apiGet<{ items?: AutopilotRun[] }>(EP.strategyAutopilotRuns, { limit: AP_RUN_LIMIT, offset: 0 })
      state.runs = data && Array.isArray(data.items) ? data.items : []
      state.runsError = ''
    } catch (err) {
      state.runsError = '运行记录加载失败：' + apErrText(err)
    } finally {
      state.runsLoading = false
    }
  }

  async function save(): Promise<boolean> {
    if (state.saving) return false
    // 选真实单时把当前交易门禁一起交给校验，避免保存后才被后端拒绝
    const built = apBuildPayload(state.config, 'web', state.status ? state.status.trading : undefined)
    if (!built.ok) {
      ui.toast(built.error, 'err')
      return false
    }
    state.saving = true
    try {
      const data = await apiPost<AutopilotStatus>(EP.strategyAutopilotConfig, built.payload)
      applyStatus(data && typeof data === 'object' ? data : null)
      ui.toast('自动寻优配置已保存', 'ok')
      return true
    } catch (err) {
      ui.toast('保存失败：' + apErrText(err), 'err')
      return false
    } finally {
      state.saving = false
    }
  }

  async function runNow(): Promise<boolean> {
    if (state.running) return false
    state.running = true
    try {
      const data = await apiPost<{ autopilotRunId?: number }>(EP.strategyAutopilotRun)
      ui.toast('已启动自动寻优 #' + (data && data.autopilotRunId ? data.autopilotRunId : '-'), 'ok')
      await Promise.all([load(true), loadRuns(true)])
      return true
    } catch (err) {
      ui.toast('启动失败：' + apErrText(err), 'err')
      return false
    } finally {
      state.running = false
    }
  }

  function reset(): void {
    state.config = apNormalizeConfig(state.status ? state.status.config : null)
  }

  return { state, dirty, active, load, loadRuns, save, runNow, reset }
}

let cached: ApSession | null = null

/** 页面级单例：切路由回来保留未保存的编辑与最近一次运行记录。 */
export function apPageSession(): ApSession {
  if (!cached) cached = createApSession()
  return cached
}
