<script setup lang="ts">
import { computed } from 'vue'
import { pagerInfo } from '../lib/format'

const props = withDefaults(
  defineProps<{ offset: number; limit: number; total: number }>(),
  { offset: 0, limit: 20, total: 0 }
)
const emit = defineEmits<{ (e: 'change', offset: number): void }>()

const info = computed(() => pagerInfo(props.offset, Math.min(props.limit, Math.max(0, props.total - props.offset))))
const prevDisabled = computed(() => props.offset <= 0)
const nextDisabled = computed(() => props.offset + props.limit >= props.total)
const page = computed(() => Math.floor(props.offset / Math.max(1, props.limit)) + 1)

function go(delta: number) {
  const next = props.offset + delta * props.limit
  if (next < 0) return
  emit('change', next)
}
</script>

<template>
  <nav class="pager" aria-label="分页">
    <span class="pager-info muted">{{ info }}<span v-if="total > limit" class="pager-page"> · 第 {{ page }} 页</span></span>
    <div class="btn-group">
      <button class="btn btn-sm" type="button" :disabled="prevDisabled" aria-label="上一页" @click="go(-1)">上一页</button>
      <button class="btn btn-sm" type="button" :disabled="nextDisabled" aria-label="下一页" @click="go(1)">下一页</button>
    </div>
  </nav>
</template>
