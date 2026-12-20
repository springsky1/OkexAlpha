<script setup lang="ts">
/* 结果排行 + 逐币明细：等价 legacy renderBtResults / renderBtCoinsInner（app.js 3842-3914） */
import { fmtInt, fmtNum, isNil } from '../../lib/format'
import { computed, ref } from 'vue'
import { btOosRate, btRate, btWinRate, btPctCell, btVerdictBadge, type BtResult } from './btLogic'

const props = defineProps<{
  rows: BtResult[]
  total: number
  active: boolean
  expanded: Record<number, boolean>
  coins: Record<number, BtResult[]>
  champAggId: number
  champCoinId: number
}>()
const emit = defineEmits<{ toggle: [row: BtResult]; pick: [aggId: number, coinId: number] }>()

type SortKey = 'netPnlPct' | 'maxDrawdownPct'
const by = ref<SortKey>()
const asc = ref(true)
function sort(key: SortKey) {
  asc.value = by.value === key ? !asc.value : key === 'maxDrawdownPct'
  by.value = key
}
function direction(key: SortKey) {
  return by.value !== key ? 'none' : asc.value ? 'ascending' : 'descending'
}
function arrow(key: SortKey) {
  return by.value !== key ? '↕' : asc.value ? '↑' : '↓'
}
const ranked = computed(() => {
  const key = by.value
  if (!key) return props.rows
  return [...props.rows].sort((a, b) => {
    const left = a[key], right = b[key]
    if (left == null || right == null) return Number(left == null) - Number(right == null)
    return asc.value ? left - right : right - left
  })
})

function summaryText(shown: number, total: number): string {
  return shown ? '只比较已加载 ' + shown + ' 组 / 共 ' + fmtInt(total) + ' 组 · 排名沿用原结果' : ''
}
</script>

<template>
  <div class="card" role="region" aria-label="候选参数">
    <div class="card-head">
      <h2>结果排行</h2>
      <span class="muted">{{ summaryText(rows.length, total) }}</span>
    </div>
    <div v-if="!rows.length" class="state">
      {{ active ? '回测进行中，暂无可排行的参数组合（粗筛完成后出现）' : '暂无结果' }}
    </div>
    <div v-else class="table-wrap">
      <table class="table-jobs">
        <thead>
          <tr>
            <th class="num">原排名</th>
            <th>候选参数</th>
            <th class="num" :aria-sort="direction('netPnlPct')">
              <button type="button" class="btn btn-xs" @click="sort('netPnlPct')">净收益率 {{ arrow('netPnlPct') }}</button>
            </th>
            <th class="num" :aria-sort="direction('maxDrawdownPct')">
              <button type="button" class="btn btn-xs" @click="sort('maxDrawdownPct')">最大回撤 {{ arrow('maxDrawdownPct') }}</button>
            </th>
            <th class="num">Sharpe</th>
            <th class="num">胜率</th>
            <th class="num">交易数</th>
            <th class="num">样本外收益</th>
            <th>verdict</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <template v-for="r in ranked" :key="r.id">
            <tr :class="champAggId === r.id ? 'is-selected' : ''" @click="emit('toggle', r)">
              <td class="num">{{ isNil(r.rank) ? '-' : r.rank }}</td>
              <td class="mono">{{ isNil(r.paramKey) ? '-' : r.paramKey }}</td>
              <td class="num" v-html="btPctCell(r.netPnlPct)"></td>
              <td class="num">{{ btRate(r.maxDrawdownPct) }}</td>
              <td class="num">{{ fmtNum(r.sharpe) }}</td>
              <td class="num">{{ btWinRate(r) }}</td>
              <td class="num">{{ fmtInt(r.tradeCount) }}</td>
              <td class="num">{{ btOosRate(r) }}</td>
              <td v-html="btVerdictBadge(r.verdict)"></td>
              <td>
                <div class="row-actions">
                  <button class="btn btn-xs" type="button" @click.stop="emit('toggle', r)">
                    {{ expanded[r.id] ? '收起' : '逐币' }}
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="expanded[r.id]" class="table-detail">
              <td colspan="10">
                <div v-if="!coins[r.id]" class="state">
                  <span class="spinner"></span><span>加载逐币明细…</span>
                </div>
                <div v-else-if="!coins[r.id].length" class="state">该组合暂无逐币明细</div>
                <div v-else class="table-detail-inner">
                  <table>
                    <thead>
                      <tr>
                        <th>instId</th>
                        <th class="num">交易数</th>
                        <th class="num">胜率</th>
                        <th class="num">净收益率</th>
                        <th class="num">最大回撤</th>
                        <th class="num">Sharpe</th>
                        <th>verdict</th>
                        <th>资金曲线</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="c in coins[r.id]" :key="c.id" :class="champCoinId === c.id ? 'is-selected' : ''">
                        <td class="mono">{{ c.instId }}</td>
                        <td class="num">{{ fmtInt(c.tradeCount) }}</td>
                        <td class="num">{{ btWinRate(c) }}</td>
                        <td class="num" v-html="btPctCell(c.netPnlPct)"></td>
                        <td class="num">{{ fmtNum(c.maxDrawdownPct) }}%</td>
                        <td class="num">{{ fmtNum(c.sharpe) }}</td>
                        <td v-html="btVerdictBadge(c.verdict)"></td>
                        <td>
                          <button class="btn btn-xs" type="button" @click.stop="emit('pick', r.id, c.id)">看曲线</button>
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
    </div>
  </div>
</template>
