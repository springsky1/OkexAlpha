<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useUiStore } from '../stores/ui'

const ui = useUiStore()
const dialogEl = ref<HTMLElement | null>(null)
const cancelEl = ref<HTMLButtonElement | null>(null)
let lastActive: HTMLElement | null = null

const FOCUSABLE = 'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'

function focusables(): HTMLElement[] {
  const root = dialogEl.value
  if (!root) return []
  return Array.from(root.querySelectorAll<HTMLElement>(FOCUSABLE)).filter((el) => el.offsetParent !== null || el === document.activeElement)
}

function onKey(e: KeyboardEvent) {
  if (!ui.modal.visible) return
  if (e.key === 'Escape') {
    e.preventDefault()
    ui.resolveModal(false)
    return
  }
  if (e.key === 'Tab') {
    const list = focusables()
    if (!list.length) {
      e.preventDefault()
      dialogEl.value?.focus()
      return
    }
    const first = list[0]
    const last = list[list.length - 1]
    const active = document.activeElement as HTMLElement | null
    if (e.shiftKey && (active === first || !dialogEl.value?.contains(active))) {
      e.preventDefault()
      last.focus()
    } else if (!e.shiftKey && (active === last || !dialogEl.value?.contains(active))) {
      e.preventDefault()
      first.focus()
    }
  }
}

watch(
  () => ui.modal.visible,
  async (visible) => {
    if (visible) {
      lastActive = document.activeElement instanceof HTMLElement ? document.activeElement : null
      document.body.classList.add('modal-open')
      await nextTick()
      cancelEl.value?.focus()
    } else {
      document.body.classList.remove('modal-open')
      if (lastActive && typeof lastActive.focus === 'function') lastActive.focus()
      lastActive = null
    }
  }
)

onMounted(() => document.addEventListener('keydown', onKey))
onBeforeUnmount(() => {
  document.removeEventListener('keydown', onKey)
  document.body.classList.remove('modal-open')
})
</script>

<template>
  <div v-if="ui.modal.visible" class="modal-backdrop" @click.self="ui.resolveModal(false)">
    <div
      ref="dialogEl"
      class="modal"
      role="dialog"
      aria-modal="true"
      aria-labelledby="modal-title"
      aria-describedby="modal-body"
      tabindex="-1"
    >
      <div class="modal-head">
        <h3 id="modal-title">{{ ui.modal.title }}</h3>
        <button class="icon-btn" type="button" aria-label="关闭确认弹窗" @click="ui.resolveModal(false)">×</button>
      </div>
      <div id="modal-body" class="modal-body" v-html="ui.modal.bodyHtml"></div>
      <div class="modal-actions">
        <button ref="cancelEl" class="btn" type="button" @click="ui.resolveModal(false)">取消</button>
        <button class="btn btn-primary" type="button" @click="ui.resolveModal(true)">{{ ui.modal.okText }}</button>
      </div>
    </div>
  </div>
</template>
