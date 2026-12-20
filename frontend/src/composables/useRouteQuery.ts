import { computed, inject, ref, watch, type WritableComputedRef } from 'vue'
import {
  routeLocationKey,
  routerKey,
  type LocationQuery,
  type LocationQueryValue,
  type RouteLocationNormalizedLoaded,
  type Router
} from 'vue-router'

interface RouteContext {
  route: RouteLocationNormalizedLoaded
  router: Router
}

/* Latest query waiting for the router to finish navigating. Two fields changed in
 * the same tick would otherwise each copy the stale route.query and the second
 * replace would undo the first. */
const pendingQuery = new WeakMap<Router, LocationQuery>()

function firstValue(v: LocationQueryValue | LocationQueryValue[] | undefined): string | null {
  if (Array.isArray(v)) v = v[0]
  return typeof v === 'string' ? v : null
}

function routeContext(): RouteContext | null {
  const route = inject(routeLocationKey, null)
  const router = inject(routerKey, null)
  if (route && router) return { route, router }
  /* mounted without a router (e.g. isolated component test) */
  return null
}

function currentQuery(ctx: RouteContext): LocationQuery {
  return pendingQuery.get(ctx.router) ?? ctx.route.query
}

function readValue(ctx: RouteContext, key: string): string | null {
  return firstValue(currentQuery(ctx)[key])
}

function applyQuery(ctx: RouteContext, mutate: (q: LocationQuery) => void): void {
  const next: LocationQuery = { ...currentQuery(ctx) }
  mutate(next)
  pendingQuery.set(ctx.router, next)
  const clear = () => {
    if (pendingQuery.get(ctx.router) === next) pendingQuery.delete(ctx.router)
  }
  try {
    Promise.resolve(ctx.router.replace({ query: next })).then(clear, clear)
  } catch (e) {
    clear()
  }
}

/**
 * Two-way binding between a component state and a URL query parameter.
 * Defaults are omitted from the URL; unknown values fall back to the default.
 * Uses router.replace so filter changes do not flood the browser history;
 * back/forward still update the value because it reads route.query.
 * Outside a router (isolated unit tests) it behaves as a plain local ref.
 */
export function useQueryString<T extends string = string>(
  key: string,
  defaultValue: T,
  allowed?: readonly T[]
): WritableComputedRef<T> {
  const ctx = routeContext()
  if (!ctx) return ref(defaultValue) as unknown as WritableComputedRef<T>
  return computed<T>({
    get() {
      const raw = readValue(ctx, key)
      if (raw === null) return defaultValue
      if (allowed && allowed.indexOf(raw as T) < 0) return defaultValue
      return raw as T
    },
    set(value) {
      const nextValue = value === defaultValue ? null : String(value)
      if (readValue(ctx, key) === nextValue) return
      applyQuery(ctx, (q) => {
        if (nextValue === null || nextValue === '') delete q[key]
        else q[key] = nextValue
      })
    }
  })
}

export function useQueryNumber(
  key: string,
  defaultValue: number,
  options: { min?: number; max?: number; integer?: boolean } = {}
): WritableComputedRef<number> {
  const ctx = routeContext()
  if (!ctx) return ref(defaultValue) as unknown as WritableComputedRef<number>
  const min = options.min ?? Number.NEGATIVE_INFINITY
  const max = options.max ?? Number.POSITIVE_INFINITY
  function parse(raw: string | null): number {
    if (raw === null || raw === '') return defaultValue
    const n = Number(raw)
    if (!Number.isFinite(n)) return defaultValue
    if (options.integer && !Number.isInteger(n)) return defaultValue
    if (n < min || n > max) return defaultValue
    return n
  }
  return computed<number>({
    get() { return parse(readValue(ctx, key)) },
    set(value) {
      const n = parse(String(value))
      const nextValue = n === defaultValue ? null : String(n)
      if (readValue(ctx, key) === nextValue) return
      applyQuery(ctx, (q) => {
        if (nextValue === null) delete q[key]
        else q[key] = nextValue
      })
    }
  })
}

export function useQueryBoolean(key: string, defaultValue = false): WritableComputedRef<boolean> {
  const ctx = routeContext()
  if (!ctx) return ref(defaultValue) as unknown as WritableComputedRef<boolean>
  return computed<boolean>({
    get() {
      const raw = readValue(ctx, key)
      if (raw === '1' || raw === 'true') return true
      if (raw === '0' || raw === 'false') return false
      return defaultValue
    },
    set(value) {
      const nextValue = value === defaultValue ? null : value ? '1' : '0'
      if (readValue(ctx, key) === nextValue) return
      applyQuery(ctx, (q) => {
        if (nextValue === null) delete q[key]
        else q[key] = nextValue
      })
    }
  })
}

/** Update several query parameters at once (e.g. a filter change that resets offset). */
export function useQueryWriter() {
  const ctx = routeContext()
  return function write(patch: Record<string, string | number | boolean | null | undefined>, options: { replace?: boolean } = {}) {
    if (!ctx) return
    const next: LocationQuery = { ...currentQuery(ctx) }
    for (const [key, value] of Object.entries(patch)) {
      if (value === null || value === undefined || value === '') delete next[key]
      else next[key] = typeof value === 'boolean' ? (value ? '1' : '0') : String(value)
    }
    pendingQuery.set(ctx.router, next)
    const clear = () => {
      if (pendingQuery.get(ctx.router) === next) pendingQuery.delete(ctx.router)
    }
    const location = { query: next }
    try {
      const p = options.replace === false ? ctx.router.push(location) : ctx.router.replace(location)
      Promise.resolve(p).then(clear, clear)
    } catch (e) {
      clear()
    }
  }
}

/**
 * Bind a reactive form object to URL query parameters in both directions.
 * `fields` maps form property name -> { key, defaultValue?, allowed? }.
 * Numeric form fields keep their number type when a value comes back from the URL.
 */
export function bindFormQuery<T extends Record<string, any>>(
  form: T,
  fields: Record<string, { key: string; defaultValue?: string; allowed?: readonly string[] }>
): void {
  for (const [field, cfg] of Object.entries(fields)) {
    const q = useQueryString(cfg.key, cfg.defaultValue ?? '', cfg.allowed as readonly string[] | undefined)
    const numeric = typeof form[field] === 'number'
    const toForm = (v: string): unknown => {
      if (!numeric) return v
      const n = Number(v)
      return Number.isFinite(n) ? n : Number(cfg.defaultValue ?? 0)
    }
    if (String(q.value) !== String(form[field] ?? '')) (form as any)[field] = toForm(q.value)
    watch(() => form[field], (v) => {
      const s = v === null || v === undefined ? '' : String(v)
      if (String(q.value) !== s) q.value = s
    })
    watch(q, (v) => {
      if (String(form[field] ?? '') !== String(v)) (form as any)[field] = toForm(String(v))
    })
  }
}
