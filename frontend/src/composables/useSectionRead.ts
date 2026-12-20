import { onScopeDispose, ref, shallowRef } from 'vue'

export function useSectionRead<T>(timeoutMs = 15_000) {
  const data = shallowRef<T | null>(null)
  const updated = ref(0)
  const loading = ref(false)
  const error = ref('')
  let key: string | undefined
  let active: { controller: AbortController; promise: Promise<boolean> } | undefined

  function clear() {
    const previous = active
    active = undefined
    key = undefined
    previous?.controller.abort()
    data.value = null
    updated.value = 0
    error.value = ''
    loading.value = false
  }

  function load(next: string, fetcher: (signal: AbortSignal) => Promise<T>): Promise<boolean> {
    if (next !== key) clear()
    if (active) return active.promise
    key = next
    loading.value = true
    error.value = ''
    const controller = new AbortController()
    const { signal } = controller
    const timeout = setTimeout(() => controller.abort(), timeoutMs)
    // Even a fetcher that ignores the signal must settle on cancellation.
    const request = new Promise<T>((resolve, reject) => {
      signal.addEventListener('abort', () => reject(new Error('请求超时，请重试')), { once: true })
      fetcher(signal).then(resolve, reject)
    })
    const promise = request.then(value => {
      if (active?.controller !== controller || signal.aborted) return false
      data.value = value
      updated.value = Date.now()
      return true
    }).catch(reason => {
      if (active?.controller === controller) {
        error.value = reason instanceof Error ? reason.message : String(reason ?? '加载失败')
      }
      return false
    }).finally(() => {
      clearTimeout(timeout)
      if (active?.controller === controller) {
        active = undefined
        loading.value = false
      }
    })
    active = { controller, promise }
    return promise
  }

  onScopeDispose(clear)
  return { data, updated, loading, error, load, clear }
}
