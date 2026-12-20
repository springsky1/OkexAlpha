<script setup lang="ts">
/* 真实马丁开单确认框：真实资金、不可撤销；确认前必须勾选风险提示 */
import { computed, ref, watch } from 'vue'
import {
  eligibleCount, realItemReasons, realItemWarnings,
  realParamsRows, realSideText, realStatusReady, realStatusSummary, realTakeGuard,
  type RealPreviewItem, type RealStatus
} from './realOrder'

const props = defineProps<{
  open: boolean
  mode: 'single' | 'batch'
  items: RealPreviewItem[]
  status: RealStatus | null
  submitting: boolean
  error: string
}>()
const emit = defineEmits<{ confirm: []; close: [] }>()

const acked = ref(false)
watch(() => props.open, (open) => { if (open) acked.value = false })
watch(() => props.items.map(i => String(i && i.signalId)).join(','), () => { acked.value = false })

const eligible = computed(() => eligibleCount(props.items))
const guard = computed(() => {
  if (!props.items.length) return '没有可展示的预检结果'
  if (props.mode === 'single') return realTakeGuard(props.items[0], props.status)
  if (!props.status) return '真实开单状态未知'
  if (!realStatusReady(props.status)) return '真实开单未就绪：' + realStatusSummary(props.status)
  if (eligible.value <= 0) return '没有可开单的信号'
  return ''
})
const confirmDisabled = computed(() => props.submitting || !props.open || !acked.value || !!guard.value || eligible.value <= 0)
const confirmText = computed(() => {
  if (props.submitting) return '提交中…'
  return props.mode === 'single' ? '确认真实开单（1 笔）' : '确认真实开单（' + eligible.value + ' 笔）'
})
function close(): void { if (!props.submitting) emit('close') }
</script>

<template>
  <div v-if="open" class="real-dialog-mask" @click.self="close">
    <div class="real-dialog card" role="dialog" aria-modal="true" aria-label="真实马丁开单确认" tabindex="-1" @keydown.esc="close">
      <div class="real-dialog-head">
        <div>
          <h2>{{ mode === 'single' ? '真实马丁开单确认' : '批量真实开单预览' }}</h2>
          <p class="danger-text">真实资金操作：会在 OKX 创建合约马丁机器人（contract_dca），创建后不可撤销，请逐项核对。</p>
        </div>
        <button type="button" class="btn btn-sm" :disabled="submitting" @click="close">关闭</button>
      </div>

      <div v-if="error" class="alert danger">{{ error }}</div>
      <div class="real-status-line">
        <span class="badge" :data-status="status && status.ready ? 'CREATED' : 'FAILED'">{{ realStatusSummary(status) }}</span>
        <span v-if="status" class="muted">模式 {{ status.mode || '-' }} · 今日已用 {{ status.usedTodayUsd ?? '-' }} / {{ status.dailyCapUsd ?? '-' }} U · 存活 {{ status.activeOrders ?? '-' }}/{{ status.maxOpenOrders ?? '-' }}</span>
      </div>

      <div class="items">
        <div v-for="item in items" :key="item.signalId" class="real-item" :data-eligible="item.eligible">
          <div class="real-item-head">
            <strong>{{ item.instId }}</strong>
            <span class="badge" :data-status="item.eligible ? 'CREATED' : 'FAILED'">{{ item.eligible ? '可开单' : '不可开单' }}</span>
            <span class="muted">{{ realSideText(item.side) }} · 信号 #{{ item.signalId }}<template v-if="item.rank != null"> · 排名 {{ item.rank }}</template></span>
          </div>
          <ul v-if="realItemReasons(item).length" class="reasons">
            <li v-for="r in realItemReasons(item)" :key="r">{{ r }}</li>
          </ul>
          <ul v-if="realItemWarnings(item).length" class="warnings">
            <li v-for="w in realItemWarnings(item)" :key="w">{{ w }}</li>
          </ul>
          <dl v-if="item.preview && item.preview.params" class="params">
            <div v-for="row in realParamsRows(item.preview.params)" :key="row.label">
              <dt>{{ row.label }}</dt><dd>{{ row.value }}</dd>
            </div>
          </dl>
          <p v-else class="muted">没有可用的开单预览（后端未返回参数）。</p>
          <p v-if="item.realBot" class="muted">已有真实记录：{{ item.realBot.status }}<template v-if="item.realBot.algoId"> · algoId={{ item.realBot.algoId }}</template></p>
        </div>
      </div>

      <div v-if="guard" class="alert danger">不能确认：{{ guard }}</div>
      <label class="ack"><input v-model="acked" type="checkbox" :disabled="submitting" /> 我已核对以上参数，确认用真实资金在 OKX 创建合约马丁机器人</label>
      <div v-if="mode === 'batch'" class="muted">本次可开单 {{ eligible }} / {{ items.length }} 笔；不可开单的会跳过，不会阻断其他币。</div>
      <div class="real-dialog-actions">
        <button type="button" class="btn" :disabled="submitting" @click="close">取消</button>
        <button type="button" class="btn btn-danger" :disabled="confirmDisabled" @click="emit('confirm')">{{ confirmText }}</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.real-dialog-mask { position: fixed; inset: 0; z-index: var(--z-modal); background: var(--color-overlay); display: flex; align-items: flex-start; justify-content: center; padding: 5vh 16px; overflow: auto; }
.real-dialog { width: min(760px, 100%); max-height: 90vh; overflow: auto; padding: 18px; }
.real-dialog-head { display: flex; justify-content: space-between; gap: 16px; align-items: flex-start; }
.real-dialog-head h2 { margin: 0 0 6px; }
.danger-text { color: var(--color-state-danger-fg); margin: 0; }
.real-status-line { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; margin: 12px 0; }
.items { display: grid; gap: 10px; }
.real-item { border: 1px solid var(--color-border); border-radius: 8px; padding: 10px 12px; }
.real-item[data-eligible=false] { border-color: var(--color-state-danger-fg); }
.real-item-head { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.reasons { color: var(--color-state-danger-fg); margin: 8px 0 0; padding-left: 20px; }
.warnings { color: var(--color-state-warn-fg); margin: 8px 0 0; padding-left: 20px; }
.params { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 4px 14px; margin: 10px 0 0; }
.params > div { display: flex; justify-content: space-between; gap: 8px; border-bottom: 1px dashed var(--color-border-subtle); padding: 2px 0; }
.params dt { color: var(--color-text-muted); }
.params dd { margin: 0; font-variant-numeric: tabular-nums; }
.ack { display: flex; gap: 8px; align-items: flex-start; margin: 14px 0; font-weight: 600; }
.real-dialog-actions { display: flex; justify-content: flex-end; gap: 10px; }
.btn-danger { background: var(--color-danger); border-color: var(--color-danger); color: var(--color-text-on-brand); }
.btn-danger:disabled { opacity: .5; }
</style>
