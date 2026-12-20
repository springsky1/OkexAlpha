/* 轮询：与 legacy startStatusTimer / startJobsTimer 同语义（可开关、固定间隔）。
   增强：页面隐藏时暂停，恢复可见后按需立即补一次；同一时刻只允许一个在途请求，
   避免慢接口下旧响应覆盖新响应。 */
import { onBeforeUnmount, onMounted, ref, type Ref } from 'vue'

export interface PollingOptions {
  enabled?: Ref<boolean> | boolean
  immediate?: boolean
}

function isHidden(): boolean {
  return typeof document !== 'undefined' && document.visibilityState === 'hidden'
}

export function usePolling(fn: () => void | Promise<void>, intervalMs: number, options: PollingOptions = {}) {
  const running = ref(false)
  let timer: ReturnType<typeof setInterval> | null = null
  let inFlight = false
  let pausedByVisibility = false

  const enabled = (): boolean => {
    const e = options.enabled
    if (e === undefined || e === null) return true
    return typeof e === 'boolean' ? e : !!e.value
  }

  function arm() {
    if (timer !== null) clearInterval(timer)
    timer = setInterval(() => void tick(), intervalMs)
  }

  async function tick() {
    if (!running.value || inFlight || isHidden()) return
    inFlight = true
    try {
      await fn()
    } catch (err) {
      /* 轮询失败由页面自身处理，这里不中断定时器 */
      console.error('polling tick failed', err)
    } finally {
      inFlight = false
    }
  }

  function start() {
    if (timer !== null) return
    running.value = true
    pausedByVisibility = false
    if (!isHidden()) {
      if (options.immediate !== false) void tick()
      arm()
    } else {
      pausedByVisibility = true
    }
  }

  function stop() {
    running.value = false
    pausedByVisibility = false
    if (timer !== null) {
      clearInterval(timer)
      timer = null
    }
  }

  function restart() {
    stop()
    if (enabled()) start()
  }

  function onVisibilityChange() {
    if (!running.value) return
    if (isHidden()) {
      if (timer !== null) {
        clearInterval(timer)
        timer = null
        pausedByVisibility = true
      }
      return
    }
    if (pausedByVisibility) {
      pausedByVisibility = false
      arm()
      void tick()
    }
  }

  onMounted(() => {
    if (typeof document !== 'undefined') document.addEventListener('visibilitychange', onVisibilityChange)
    if (enabled()) start()
  })
  onBeforeUnmount(() => {
    if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', onVisibilityChange)
    stop()
  })

  return { running, start, stop, restart, tick }
}
