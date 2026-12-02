<script setup lang="ts">
/* 因子拆解抽屉：五个因子的 raw / 分位 / 权重 / 贡献，缺数据的行标灰 */
import StateBlock from '../../components/StateBlock.vue'
import { factorRows, labelOfReject, rawScoreText, type ScreenRow } from './logic'

const props = defineProps<{ row: ScreenRow | null }>()
const emit = defineEmits<{ close: [] }>()

/* props 在模板里直接用 row，脚本里不需要再解构 */
void props
</script>

<template>
  <div v-if="row" class="card" data-drawer="screener-row">
    <div class="card-head">
      <h2>{{ row.instId }}</h2>
      <div class="card-actions">
        <span class="muted">{{ row.passed ? '通过' : '落选 ' + labelOfReject(row.rejectCode) }}</span>
        <button class="btn btn-xs" type="button" @click="emit('close')">关闭</button>
      </div>
    </div>
    <p class="muted">{{ rawScoreText(row.components) }} · rank {{ row.rank === null ? '-' : row.rank }}</p>
    <StateBlock v-if="!row.passed" kind="empty" text="落选行不打分，没有因子明细" />
    <div v-else class="table-wrap">
      <table>
        <thead>
          <tr>
            <th>因子</th>
            <th class="num">raw</th>
            <th class="num">分位 0-1</th>
            <th class="num">权重</th>
            <th class="num">贡献</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="f in factorRows(row.components)" :key="f.key" :class="{ 'is-muted': f.missing }">
            <td>{{ f.label }}</td>
            <td class="num">{{ f.raw }}</td>
            <td class="num">{{ f.pctl }}</td>
            <td class="num">{{ f.weight }}</td>
            <td class="num">{{ f.contribution }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>