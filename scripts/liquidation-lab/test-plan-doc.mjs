// 方案文档一致性测试：把 verify-params.mjs 的复算结果与文档表格做断言比对
// 运行：node scripts/liquidation-lab/test-plan-doc.mjs
import fs from 'node:fs';
import path from 'node:path';

const DOC = path.resolve('docs/MARTINGALE-LIQUIDATION-ROBOT-PLAN.md');
const doc = fs.readFileSync(DOC, 'utf8');

const EQ = 1000, PX = 44350, ctVal = 0.01, lotSz = 0.01, MMR = 0.005, FEE = 0.0005;
const presets = {
  P1: { capPct: 6, lev: 3, L: 5, step: 1.5, scale: 1.3, tp: 1.2 },
  P2: { capPct: 8, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5 },
  P3: { capPct: 10, lev: 8, L: 8, step: 1.5, scale: 1.5, tp: 1.5 },
};

function compute(P) {
  const capUsd = (EQ * P.capPct) / 100;
  const w = Array.from({ length: P.L }, (_, i) => P.scale ** i);
  const wsum = w.reduce((a, b) => a + b, 0);
  const n1 = (capUsd * P.lev) / wsum;
  const contracts = w.map((x) => {
    const raw = (n1 * x) / (PX * ctVal);
    return Math.ceil(raw / lotSz) * lotSz;
  });
  const notional = contracts.map((c) => c * ctVal * PX);
  const margin = notional.map((n) => n / P.lev);
  const trig = contracts.map((_, i) => PX * (1 - P.step / 100) ** i);
  const sumN = notional.reduce((a, b) => a + b, 0);
  const sumInv = notional.reduce((s, n, i) => s + n / trig[i], 0);
  const avg = sumN / sumInv;
  const liqPx = avg * (1 - 1 / P.lev + MMR);
  const netTp = sumN * (P.tp / 100) - sumN * FEE * 2;
  const marginSum = margin.reduce((a, b) => a + b, 0);
  const layerDD = contracts.map((_, k) => {
    const nn = notional.slice(0, k + 1).reduce((a, b) => a + b, 0);
    const inv = notional.slice(0, k + 1).reduce((s, n, i) => s + n / trig[i], 0);
    return +(((nn * (trig[k] / (nn / inv) - 1)) / capUsd) * 100).toFixed(1);
  });
  return { wsum, n1, contracts, sumN, marginSum, marginPct: (marginSum / EQ) * 100, trig, avg, liqPx, netTp, layerDD };
}

const R = Object.fromEntries(Object.entries(presets).map(([k, P]) => [k, compute(P)]));
let pass = 0, fail = 0;
const ok = (cond, msg) => { if (cond) { pass++; } else { fail++; console.log('FAIL ' + msg); } };
const has = (s, msg) => ok(doc.includes(s), msg + ' —— 文档缺少: ' + s);
const lacks = (s, msg) => ok(!doc.includes(s), msg + ' —— 文档残留旧值: ' + s);

// --- 1. 结构性检查 ---
has('## 0. 结论先行', '第 0 节存在');
has('## 1. 数据口径与来源', '第 1 节存在');
has('## 2. 假设验证', '第 2 节存在');
has('## 3. 机器人设计', '第 3 节存在');
has('## 4. 测试运行方案', '第 4 节存在');
has('## 5. 运行结束后的决策规则', '第 5 节存在');
has('## 6. 风险提示与边界', '第 6 节存在');
has('## 8. 复现说明', '第 8 节存在');

// --- 2. 参数表必须与复算一致 ---
const p2 = R.P2;
ok(p2.wsum.toFixed(2) === '16.32', 'P2 几何权重和 = 16.32，实算 ' + p2.wsum.toFixed(2));
const fmtC = (a) => a.map((x) => x.toFixed(2)).join('/');
ok(fmtC(p2.contracts) === '0.06/0.08/0.11/0.16/0.22/0.30', 'P2 逐层张数，实算 ' + fmtC(p2.contracts));
ok(p2.sumN.toFixed(2) === '412.46', 'P2 满层名义 = 412.46，实算 ' + p2.sumN.toFixed(2));
ok(p2.marginSum.toFixed(2) === '82.49', 'P2 满层保证金 = 82.49，实算 ' + p2.marginSum.toFixed(2));
ok(p2.marginPct.toFixed(2) === '8.25', 'P2 保证金占权益 = 8.25%，实算 ' + p2.marginPct.toFixed(2));
ok(Math.abs(p2.netTp - 5.77) < 0.01, 'P2 止盈净利 ≈ 5.77，实算 ' + p2.netTp.toFixed(2));
ok(Math.abs((p2.liqPx / PX - 1) * 100 + 24.88) < 0.02, 'P2 强平距首仓 ≈ -24.88%，实算 ' + ((p2.liqPx / PX - 1) * 100).toFixed(2));
ok(p2.layerDD[4] === -9.4 && p2.layerDD[5] === -16.2, 'P2 第5/6层浮亏 -9.4/-16.2，实算 ' + p2.layerDD[4] + '/' + p2.layerDD[5]);

has('0.06/0.08/0.11/0.16/0.22/0.30', '文档含 P2 取整后张数');
has('$412.46', '文档含 P2 满层名义');
has('$82.49', '文档含 P2 满层保证金');
has('8.25%', '文档含 P2 实际保证金占比');
has('$26.61', '文档含 P2 首仓名义');
has('8.5%', '文档含执行层 8.5% 配置上限');

// --- 3. 旧值必须清除 ---
lacks('403.58', 'P2 满层名义旧值已清除');
lacks('80.72', 'P2 满层保证金旧值已清除');
lacks('8.07%', 'P2 旧占比已清除');
lacks('%每√h', 'RV 单位旧写法已清除');
lacks('−$0.73（RV 门控下）', '2 天期望的单一口径说法已澄清');

// --- 4. 熔断阈值必须按预设分档 ---
ok(/P2[^|]{0,20}−12%[^|]{0,40}P1[^|]{0,10}−5%/.test(doc) || doc.includes('P2 ≤ −12%（P1 ≤ −5%，P3 ≤ −10%）'), 'K2 熔断阈值按预设分档');
has('P1 绝不能沿用 −12%', 'P1 熔断不可达已被显式说明');
ok(Math.abs(R.P1.layerDD[4] + 7) < 0.05, 'P1 满层浮亏 -7.0%，实算 ' + R.P1.layerDD[4] + '（据此 -12% 不可达）');

// --- 5. 关键结论锚点 ---
has('0.631', 'C1 lag0 相关系数 0.631');
has('39.3%', 'C2 事件命中率 39.3%');
has('39.0%', '门控后马丁亏损率 39.0%');
has('57.6%', '同门控下 单次开仓亏损率 57.6%（归因证据）');
has('0.145%', 'RV 门控阈值 σ1m 0.145%');
has('2.5.1 45 分钟实时强平流', '实时流样本外验证小节存在');
has('36.3%', '实时流多头占比 36.3%（与 24h 的 73.4% 相反，佐证 C4）');
has('51.6%', '实时流零爆仓分钟占比 51.6%（零样本必须补 0 的证据）');
has('抽样', 'OKX 强平推送为抽样这一官方口径已写明');
has('−24.88%', 'P2 强平距首仓');

// --- 6. 表结构 ---
const rows = doc.split('\n');
const SEP = /^\|(\s*:?-{2,}:?\s*\|)+$/;
let tables = 0, tableErr = 0;
for (let i = 0; i < rows.length; i++) {
  const L = rows[i].trim();
  if (!SEP.test(L.replace(/\s/g, ''))) continue;
  tables++;
  const hdr = (rows[i - 1] || '').trim();
  if ((hdr.split('|').length - 2) !== (L.split('|').length - 2)) { tableErr++; console.log('FAIL 表头列数不匹配 at line ' + i); }
}
ok(tableErr === 0, '全部表格列数一致');
ok(tables >= 20, '表格数量 ' + tables + ' ≥ 20');

console.log('');
console.log('tables=' + tables + ' assertions: pass=' + pass + ' fail=' + fail);
if (fail > 0) { console.log('RESULT: FAILED'); process.exit(1); }
console.log('RESULT: PASS');