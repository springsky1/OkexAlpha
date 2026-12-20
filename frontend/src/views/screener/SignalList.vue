<script setup lang="ts">
/* 信号列表：PENDING 才能采纳；采纳会按最低可开张数开一笔影子单 */
import { computed, ref } from 'vue'
import StateBlock from '../../components/StateBlock.vue'
import { fmtNum, fmtTime } from '../../lib/format'
import { SIGNAL_LABELS, takeEnabled, ttlText, type SignalRow } from './logic'
import { realOrderStatusLabel } from './realOrder'

const props = defineProps<{
  signals: SignalRow[]; loading: boolean; error: string; busyId: number; nowMs: number; updated: number
}>()
const emit = defineEmits<{ take: [id: number]; 'real-preview': [id: number]; retry: [] }>()
const filter = ref('')
const rows = computed(() => props.signals.map(s => ({
  ...s, status: s.status === 'PENDING' && !takeEnabled(s, props.nowMs) ? 'EXPIRED' : s.status
})))
const visible = computed(() => rows.value.filter(s => !filter.value || s.status === filter.value))

function priceText(v: unknown): string {
  return v === null || v === undefined ? '-' : fmtNum(v)
}
</script>

<template>
  <div class="card" role="region" aria-label="最近信号">
    <div class="card-head">
      <h2>最近信号 · 已加载 {{ signals.length }} 条</h2>
      <span class="muted">独立于本轮统计 · 采纳按最低张数写入影子账本，不会真实下单；真实马丁需先预览再二次确认</span>
    </div>
    <div v-if="error" class="alert danger">
      {{ error }} <span v-if="updated">上次成功 {{ fmtTime(updated) }}</span>
      <button class="btn btn-xs" @click="emit('retry')">重试信号</button>
    </div>
    <div class="page-actions">
      <button v-for="(label, key) in { '': '全部', ...SIGNAL_LABELS }" :key="key" class="btn btn-sm"
        :aria-pressed="filter === key" @click="filter = key">
        {{ label }} · {{ key ? rows.filter(s => s.status === key).length : rows.length }}
      </button>
    </div>
    <StateBlock v-if="loading && !signals.length" kind="loading" text="加载信号…" />
    <StateBlock v-else-if="!visible.length" kind="empty" text="暂无匹配信号" />
    <div v-else class="table-wrap">
      <table>
        <thead>
          <tr>
            <th>#</th>
            <th>合约</th>
            <th>方向</th>
            <th class="num">分数</th>
            <th class="num">信号价</th>
            <th>生成时间</th>
            <th>TTL</th>
            <th>状态</th>
            <th></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="s in visible" :key="s.id">
            <td>{{ s.id }}</td>
            <td>{{ s.instId }}</td>
            <td>{{ s.side }}</td>
            <td class="num">{{ fmtNum(s.score) }}</td>
            <td class="num">{{ priceText(s.priceAtSignal) }}</td>
            <td>{{ fmtTime(s.signalTsMs) }}</td>
            <td class="muted">{{ ttlText(s, nowMs) }}</td>
            <td>
              <span class="badge" :data-status="s.status">{{ SIGNAL_LABELS[s.status] || s.status }}</span>
              <span v-if="s.realBot" class="badge real-bot" :data-status="s.realBot.status" :title="s.realBot.error || ''">真实·{{ realOrderStatusLabel(s.realBot.status) }}</span>
            </td>
            <td>
              <button
                class="btn btn-xs btn-primary"
                type="button"
                :disabled="!takeEnabled(s, nowMs) || !!busyId || !!error"
                :aria-busy="busyId === s.id ? 'true' : 'false'"
                @click="emit('take', s.id)"
              >
                {{ busyId === s.id ? '采纳中…' : '采纳到影子账本' }}
              </button>
              <button class="btn btn-xs" type="button" :disabled="!!busyId || !!error" @click="emit('real-preview', s.id)">
                真实马丁
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
[aria-pressed=true] { border-color: var(--brand); color: var(--brand); }
.table-wrap { max-height: 420px; overflow: auto; }
.real-bot { margin-left: 4px; }
</style>
