<script setup lang="ts">
/* 信号列表：PENDING 才能采纳；采纳会按最低可开张数开一笔影子单 */
import StateBlock from '../../components/StateBlock.vue'
import { fmtNum, fmtTime } from '../../lib/format'
import { signalBadge, takeEnabled, ttlText, type SignalRow } from './logic'

const props = defineProps<{ signals: SignalRow[]; loading: boolean; error: string; busyId: number; nowMs: number }>()
const emit = defineEmits<{ take: [id: number] }>()

function priceText(v: unknown): string {
  return v === null || v === undefined ? '-' : fmtNum(v)
}
</script>

<template>
  <div class="card">
    <div class="card-head">
      <h2>开单信号</h2>
      <span class="muted">GET /api/v1/strategy/screener/signals · 采纳只开影子单（v1 不自动真实下单）</span>
    </div>
    <StateBlock v-if="loading && !signals.length" kind="loading" text="加载信号…" />
    <StateBlock v-else-if="error" kind="error" :text="error" />
    <StateBlock v-else-if="!signals.length" kind="empty" text="暂无信号（跑一轮后按 top-n 生成）" />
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
          <tr v-for="s in signals" :key="s.id">
            <td>{{ s.id }}</td>
            <td>{{ s.instId }}</td>
            <td>{{ s.side }}</td>
            <td class="num">{{ fmtNum(s.score) }}</td>
            <td class="num">{{ priceText(s.priceAtSignal) }}</td>
            <td>{{ fmtTime(s.signalTsMs) }}</td>
            <td class="muted">{{ ttlText(s, nowMs) }}</td>
            <td v-html="signalBadge(s.status)"></td>
            <td>
              <button
                class="btn btn-xs btn-primary"
                type="button"
                :disabled="!takeEnabled(s, nowMs) || busyId === s.id"
                :aria-busy="busyId === s.id ? 'true' : 'false'"
                @click="emit('take', s.id)"
              >
                {{ busyId === s.id ? '开单中…' : '采纳开单' }}
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>