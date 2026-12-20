<script setup lang="ts">
import { useUiStore } from '../stores/ui'
const ui = useUiStore()
</script>

<template>
  <div class="toast-stack" aria-live="polite" aria-atomic="false">
    <div v-for="t in ui.toasts" :key="t.id" class="toast" :class="'is-' + t.kind" role="status">
      <span class="toast-msg">{{ t.msg }}</span>
      <button class="toast-close" type="button" aria-label="关闭提示" @click="ui.dismiss(t.id)">×</button>
    </div>
  </div>
</template>
