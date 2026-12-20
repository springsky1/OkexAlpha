<script setup lang="ts">
defineProps<{ items: readonly { label: string; value: string | number; hint?: string; tone?: string; action?: string }[] }>()
const emit = defineEmits<{ select: [action: string] }>()
</script>

<template>
  <div class="metric-strip">
    <component v-for="item in items" :key="item.label" :is="item.action ? 'button' : 'div'"
      :type="item.action ? 'button' : undefined" class="metric-tile" :data-tone="item.tone"
      @click="item.action && emit('select', item.action)">
      <span>{{ item.label }} <span v-if="item.action" aria-hidden="true">›</span></span>
      <strong>{{ item.value }}</strong>
      <small v-if="item.hint">{{ item.hint }}</small>
    </component>
  </div>
</template>

<style scoped>
.metric-strip { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 152px), 1fr)); gap: var(--space-4); margin-block: var(--space-4); }
.metric-tile { display: flex; flex-direction: column; align-items: flex-start; text-align: left; min-width: 0; gap: var(--space-2); padding: var(--space-6); border: 1px solid var(--color-border); border-radius: var(--radius-lg); background: var(--color-bg-panel); color: var(--color-text-muted); font: inherit; overflow-wrap: anywhere; white-space: normal; }
.metric-tile strong { color: var(--color-text); font-size: 1.35em; font-variant-numeric: tabular-nums; }
.metric-tile small { line-height: 1.4; }
button.metric-tile { cursor: pointer; }
button.metric-tile:is(:hover, :focus-visible) { background: var(--color-bg-hover); border-color: var(--color-brand); }
.metric-tile[data-tone="bad"] strong { color: var(--color-danger); }
.metric-tile[data-tone="warn"] strong { color: var(--color-warn); }
.metric-tile[data-tone="good"] strong { color: var(--color-up); }
.metric-tile[data-tone="info"] strong { color: var(--color-brand-ink); }
@media (max-width: 540px) {
  .metric-strip { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .metric-tile { padding: var(--space-4); }
  .metric-tile:last-child:nth-child(odd) { grid-column: 1 / -1; }
}
</style>
