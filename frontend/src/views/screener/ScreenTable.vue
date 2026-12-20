<script setup lang="ts">
/* 本轮筛选明细：只渲染后端返回的行，点「因子」把整行交给父页面开抽屉 */
import StateBlock from '../../components/StateBlock.vue'
import { fmtNum } from '../../lib/format'
import { labelOfReject, type ScreenRow } from './logic'

defineProps<{ rows: (ScreenRow & { reasons: string[] })[]; loading: boolean; error: string }>()
const emit = defineEmits<{ pick: [row: ScreenRow] }>()

function rankText(v: unknown): string {
  return v === null || v === undefined ? '-' : String(v)
}
</script>

<template>
  <div class="card" role="region" aria-label="合约清单">
    <div class="card-head">
      <h2>合约清单 · {{ rows.length }}</h2>
      <span class="muted">点合约查看五因子</span>
    </div>
    <StateBlock v-if="loading && !rows.length" kind="loading" text="加载筛选结果…" />
    <StateBlock v-else-if="error" kind="error" :text="error" />
    <StateBlock v-else-if="!rows.length" kind="empty" text="已加载结果中没有匹配的合约" />
    <div v-else class="table-wrap">
      <table>
        <thead>
          <tr>
            <th>rank</th>
            <th>合约</th>
            <th class="num">分数</th>
            <th>结果</th>
            <th>说明</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(r, i) in rows" :key="r.instId + '-' + i">
            <td>{{ rankText(r.rank) }}</td>
            <td><button class="btn btn-xs" type="button" @click="emit('pick', r)">{{ r.instId }}</button></td>
            <td class="num">{{ fmtNum(r.score) }}</td>
            <td>
              <span class="badge" :data-status="r.passed ? 'DONE' : 'FAILED'">
                {{ r.passed ? '通过' : '落选' }}
              </span>
            </td>
            <td class="muted">{{ r.reasons.map(labelOfReject).join('、') || '-' }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>
