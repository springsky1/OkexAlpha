<script setup lang="ts">
withDefaults(
  defineProps<{ kind?: 'loading' | 'empty' | 'error' | 'skeleton'; text?: string; retryText?: string; compact?: boolean }>(),
  { kind: 'empty', text: '暂无数据', retryText: '', compact: false }
)
const emit = defineEmits<{ (e: 'retry'): void }>()
</script>

<template>
  <div
    class="state"
    :class="[kind === 'error' ? 'is-error' : '', kind === 'skeleton' ? 'is-skeleton' : '', compact ? 'is-compact' : '']"
    :role="kind === 'error' ? 'alert' : 'status'"
    :aria-live="kind === 'error' ? 'assertive' : 'polite'"
  >
    <template v-if="kind === 'skeleton'">
      <span class="skeleton-line" aria-hidden="true"></span>
      <span class="skeleton-line skeleton-line-short" aria-hidden="true"></span>
      <span class="sr-only">{{ text }}</span>
    </template>
    <template v-else>
      <span v-if="kind === 'loading'" class="spinner" aria-hidden="true"></span>
      <span>{{ text }}</span>
      <button v-if="kind === 'error' && retryText" class="btn btn-sm" type="button" @click="emit('retry')">{{ retryText }}</button>
    </template>
  </div>
</template>
