<script setup lang="ts">
/* 选币真实马丁开单状态与最近记录：预览入口只读；真正创建由确认框二次确认 */
import { computed } from 'vue'
import { fmtNum, fmtTime } from '../../lib/format'
import {
  realBlockerLines, realConfirmPhrase, realOrderStatusLabel, realStatusReady, realStatusSummary,
  realSwitchSourceText,
  type RealBotRow, type RealStatus
} from './realOrder'

const props = defineProps<{
  status: RealStatus | null
  orders: RealBotRow[]
  loading: boolean
  busy: boolean
  snapshotId: number | null
  switching?: boolean
}>()
const emit = defineEmits<{ 'batch-preview': []; retry: []; 'toggle-real-enabled': [enabled: boolean, confirm: string] }>()
const ready = computed(() => realStatusReady(props.status))
const blockers = computed(() => realBlockerLines(props.status))
const orders = computed(() => Array.isArray(props.orders) ? props.orders : [])
function requestToggle(): void {
  if (!props.status || props.switching) return
  if (props.status.realEnabled) { emit('toggle-real-enabled', false, ''); return }
  emit('toggle-real-enabled', true, realConfirmPhrase(props.status))
}
</script>

<template>
  <div class="card real-panel" role="region" aria-label="真实马丁开单">
    <div class="card-head">
      <h2>真实马丁开单（OKX contract_dca）</h2>
      <span class="muted">默认关闭；开启后仍需通过实盘门禁与资金/每日额度/去重检查</span>
    </div>
    <div class="status-row">
      <span class="badge" :data-status="ready ? 'CREATED' : 'FAILED'">{{ realStatusSummary(status) }}</span>
      <template v-if="status">
        <span class="switch-wrap">
          <button type="button" role="switch" class="switch" :class="{ on: status.realEnabled }"
            :aria-checked="status.realEnabled ? 'true' : 'false'" aria-label="真实开单开关"
            :disabled="switching" @click="requestToggle">
            <span class="switch-knob"></span>
          </button>
          <span class="switch-text">{{ switching ? '处理中…' : (status.realEnabled ? '真实开单：已开启' : '真实开单：已关闭') }}</span>
        </span>
      </template>
      <span v-if="status" class="muted">模式 {{ status.mode || '-' }} · 真实策略 #{{ status.realStrategyId ?? '-' }} · 首单 {{ status.realInitOrdAmtUsd ?? '-' }} U · 单批上限 {{ status.maxOrdersPerRun ?? '-' }} 笔</span>
      <button type="button" class="btn btn-xs" :disabled="loading" @click="emit('retry')">刷新状态</button>
    </div>
    <div v-if="status" class="switch-source muted">
      开关来源：{{ realSwitchSourceText(status) }}
      <span v-if="status.persistError" class="err"> · 持久化异常：{{ status.persistError }}</span>
    </div>
    <div v-if="status" class="metrics">
      <span>今日已用 <strong>{{ fmtNum(status.usedTodayUsd) }}</strong> / {{ fmtNum(status.dailyCapUsd) }} U</span>
      <span>剩余额度 <strong>{{ status.remainingTodayUsd != null && status.remainingTodayUsd >= 0 ? fmtNum(status.remainingTodayUsd) : '不限' }}</strong> U</span>
      <span>存活机器人 <strong>{{ status.activeOrders ?? 0 }}</strong> / {{ status.maxOpenOrders ?? '-' }}</span>
      <span>提交中 <strong>{{ status.claimedOrders ?? 0 }}</strong></span>
    </div>
    <div v-if="status && status.note" class="muted">{{ status.note }}</div>
    <ul v-if="blockers.length" class="blockers">
      <li v-for="b in blockers" :key="b">{{ b }}</li>
    </ul>
    <div class="page-actions">
      <button type="button" class="btn btn-primary" :disabled="busy || snapshotId == null" @click="emit('batch-preview')">
        {{ busy ? '生成预览…' : '批量真实开单预览' }}
      </button>
      <span v-if="snapshotId == null" class="muted">还没有快照，无法批量预览</span>
    </div>
    <details class="orders" open>
      <summary>最近真实开单记录 · {{ orders.length }} 条</summary>
      <div v-if="!orders.length" class="muted">暂无真实开单记录</div>
      <div v-else class="table-wrap">
        <table>
          <thead><tr><th>时间</th><th>#</th><th>合约</th><th>方向</th><th>状态</th><th>algoId</th><th class="num">首单</th><th class="num">名义</th><th>错误</th></tr></thead>
          <tbody>
            <tr v-for="o in orders" :key="o.id ?? (o.signalId + '-' + o.createdAtMs)">
              <td>{{ o.createdAtMs ? fmtTime(o.createdAtMs) : '-' }}</td>
              <td>{{ o.signalId ?? '-' }}</td>
              <td>{{ o.instId || '-' }}</td>
              <td>{{ o.side || '-' }}</td>
              <td><span class="badge" :data-status="o.status">{{ realOrderStatusLabel(o.status) }}</span></td>
              <td class="mono">{{ o.algoId || '-' }}</td>
              <td class="num">{{ fmtNum(o.initOrdAmt) }}</td>
              <td class="num">{{ fmtNum(o.notionalUsd) }}</td>
              <td class="err">{{ o.error || '-' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </details>
  </div>
</template>

<style scoped>
.real-panel { margin-bottom: 16px; }
.status-row { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; margin-bottom: 8px; }
.switch-source { margin-bottom: 6px; font-size: 12px; }
.switch-wrap { display: inline-flex; align-items: center; gap: 8px; }
.switch { position: relative; width: 40px; height: 22px; border-radius: 11px; border: 1px solid var(--color-border); background: var(--color-border); padding: 0; cursor: pointer; transition: background .15s; }
.switch:disabled { opacity: .6; cursor: wait; }
.switch .switch-knob { position: absolute; top: 2px; left: 2px; width: 16px; height: 16px; border-radius: 50%; background: var(--color-bg-panel); transition: transform .15s; box-shadow: 0 1px 2px rgba(0,0,0,.25); }
.switch.on { background: var(--color-up); border-color: var(--color-ok); }
.switch.on .switch-knob { transform: translateX(18px); }
.switch-text { font-size: 12px; }
.metrics { display: flex; flex-wrap: wrap; gap: 16px; margin: 8px 0; color: var(--color-text-muted); }
.metrics strong { color: var(--color-text); font-variant-numeric: tabular-nums; }
.blockers { color: var(--color-state-danger-fg); margin: 8px 0; padding-left: 20px; }
.orders { margin-top: 10px; }
.table-wrap { max-height: 300px; overflow: auto; }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 12px; }
.err { color: var(--color-state-danger-fg); max-width: 260px; overflow-wrap: anywhere; }
</style>
