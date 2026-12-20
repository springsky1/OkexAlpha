// 文档一致性回归测试：把 docs/MARTINGALE-GRID-100U-TEST-PLAN.md 的关键数字与实测 JSON 对齐。
// 运行：node scripts/liquidation-lab/test-grid-doc.mjs
import fs from 'node:fs';
import path from 'node:path';
const DOC = 'docs/MARTINGALE-GRID-100U-TEST-PLAN.md';
const RPT = 'reports/liquidation-lab';
const doc = fs.readFileSync(DOC, 'utf8');
const dec = JSON.parse(fs.readFileSync(path.join(RPT, 'grid-decompose.json'), 'utf8'));
const inv = JSON.parse(fs.readFileSync(path.join(RPT, 'grid-inventory.json'), 'utf8'));
const pg = JSON.parse(fs.readFileSync(path.join(RPT, 'param-design-grid.json'), 'utf8'));
const sw = JSON.parse(fs.readFileSync(path.join(RPT, 'grid-stopsweep.json'), 'utf8'));
let pass = 0, fail = 0;
const checks = [];
function ok(name, cond, extra) { if (cond) { pass++; } else { fail++; checks.push('FAIL ' + name + (extra !== undefined ? ' :: ' + extra : '')); } }
function has(s) { return doc.includes(s); }
function num(x, d = 3) { return Number(x).toFixed(d); }
// 文档正文用的是「−$0.034 / +$0.139」这种带符号带美元的形式
function r3(x) { return (Math.sign(x) * Math.round(Math.abs(x) * 1000)) / 1000; }
function usd(x, sign) { return (x < 0 ? '−$' : (sign ? '+$' : '$')) + Math.abs(r3(x)).toFixed(3); }
function minus(s) { return s.replace(/-/g, '−'); }

// 1. 节结构（八节 + 结论先行）
for (const h of ['## 0. 结论先行','## 1. 数据口径与来源','## 2. 能否吃到这个波动','## 3. 机器人设计','## 4. 测试运行方案','## 5. 运行结束后的决策规则','## 6. 风险提示与边界','## 7. 参数与指标速查','## 8. 复现说明'])
  ok('节存在 ' + h, has(h));

// 2. 主结果表与 grid-decompose 逐项比对
const b = dec.coins.BTC.baseline, e = dec.coins.ETH.baseline;
for (const row of b) {
  ok('BTC ' + row.horizon + ' 均值', has(usd(row.mean)), usd(row.mean));
  ok('BTC ' + row.horizon + ' 收割', has(usd(row.tpProfit, true)), usd(row.tpProfit, true));
  ok('BTC ' + row.horizon + ' 库存', has(usd(row.exitPnl)), usd(row.exitPnl));
}
for (const row of e) ok('ETH ' + row.horizon + ' 均值', has(usd(row.mean)), usd(row.mean));
const e2ForCheck = e.find((r) => r.horizon === 2880);
// ETH 库存只有 2 天口径写进了正文（2.3 节末尾），其余窗口不在文档里
ok('ETH 2d 库存', has(usd(e2ForCheck.exitPnl)), usd(e2ForCheck.exitPnl));

// 3. 机制锚点：库存/收割比、每轮收割
const d2 = b.find((r) => r.horizon === 2880);
ok('2 天收割 1.024', Math.abs(d2.tpProfit - 1.0236) < 1e-3, d2.tpProfit);
ok('2 天库存 -1.493', Math.abs(d2.exitPnl + 1.4928) < 1e-3, d2.exitPnl);
ok('库存/收割比 1.46', Math.abs(d2.exitPnl / d2.tpProfit + 1.46) < 0.01, (d2.exitPnl / d2.tpProfit).toFixed(3));
ok('每轮收割 0.231', Math.abs(d2.tpProfit / d2.tpCount - 0.231) < 1e-3, (d2.tpProfit / d2.tpCount).toFixed(4));
ok('库存/收割比随窗口恶化', dec.coins.BTC.baseline.every((r, i, arr) => i === 0 || Math.abs(r.exitPnl / r.tpProfit) >= Math.abs(arr[i - 1].exitPnl / arr[i - 1].tpProfit) - 0.02));
ok('文中含 1.46', has('1.46'));
ok('文中含 6.5 轮', has('6.5 轮'));
ok('文中含每轮 0.231', has('$0.231'));
const e2 = e.find((r) => r.horizon === 2880);
ok('ETH 2d 库存/收割 1.38', Math.abs(e2.exitPnl / e2.tpProfit + 1.38) < 0.01, (e2.exitPnl / e2.tpProfit).toFixed(3));

// 4. 参数表与 param-design-grid 比对（BTC / ETH 的 coins 键是带 -USDT-SWAP 的 instId，配置在 byConfig 数组里）
const gA = pg.coins['BTC-USDT-SWAP'].byConfig.find((c) => c.id === 'G-A');
ok('G-A 存在', !!gA);
if (gA) {
  ok('首仓张数 0.03', Math.abs(gA.lots[0] - 0.03) < 1e-9, JSON.stringify(gA.lots));
  ok('首仓名义 13.3', Math.abs(gA.notionals[0] - 13.3) < 0.02, gA.notionals[0]);
  ok('单侧满层名义', Math.abs(gA.perSideNotional - 62.09) < 0.02, gA.perSideNotional);
  ok('两侧满层名义', Math.abs(gA.twoSideNotional - 124.18) < 0.02, gA.twoSideNotional);
  ok('保证金', Math.abs(gA.margin - 24.84) < 0.02, gA.margin);
  ok('强平距离', Math.abs(gA.liqDistPct + 22.44) < 0.02, gA.liqDistPct);
  ok('满层均价', Math.abs(gA.avgL - 42727.83) < 0.05, gA.avgL);
  ok('止盈价', Math.abs(gA.tpL - 43368.75) < 0.05, gA.tpL);
}
ok('文中含 $13.30', has('$13.30'));
ok('文中含 $124.18', has('$124.18'));
ok('文中含 $24.84', has('$24.84'));
ok('文中含 −22.44%', has('−22.44%'));
ok('文中含 42,727.83', has('42,727.83'));
ok('文中含 43,368.75', has('43,368.75'));
ok('文中含 41,728.92', has('41,728.92'));
ok('文中含 47,050.92', has('47,050.92'));

// 5. 满层浮亏（ddDown 最后一行）= -0.67，占 capUsd 2.22%
const ddLast = gA && gA.ddDown[gA.ddDown.length - 1];
ok('满层浮亏 -0.67', !!ddLast && Math.abs(ddLast.pnl + 0.67) < 0.02, ddLast && ddLast.pnl);
ok('满层浮亏占上限 -2.22%', !!ddLast && Math.abs(ddLast.pctOfCap + 2.22) < 0.02, ddLast && ddLast.pctOfCap);
ok('文中含 −$0.67', has('−$0.67'));
ok('文中含 2.22%', has('2.22%'));

// 6. 熔断可达性（grid-stopsweep：满层后还需再走的百分比 + 2 天净值）
function swRow(coin, variant, horizon) {
  const c = sw.coins[coin];
  if (!c) return null;
  return (c.rows || []).find((r) => r.variant === variant && r.horizon === horizon) || null;
}
const reach = sw.coins.BTC.reach;
ok('可达行程 s12 = 6.10%', !!reach.s12 && Math.abs(reach.s12.extraMovePctNeeded - 6.10) < 0.01, reach.s12 && reach.s12.extraMovePctNeeded);
ok('可达行程 s20 = 11.09%', !!reach.s20 && Math.abs(reach.s20.extraMovePctNeeded - 11.09) < 0.01, reach.s20 && reach.s20.extraMovePctNeeded);
ok('可达行程 s30 = 17.32%', !!reach.s30 && Math.abs(reach.s30.extraMovePctNeeded - 17.32) < 0.01, reach.s30 && reach.s30.extraMovePctNeeded);
ok('满层浮亏 -0.67 一致', !!reach.s30 && Math.abs(reach.s30.fullLayerLossUsd + 0.67) < 0.02, reach.s30 && reach.s30.fullLayerLossUsd);
const swNone = swRow('BTC', 'none', 2880), swS12 = swRow('BTC', 's12', 2880);
const swS30to = swRow('BTC', 's30+to120', 2880);
const swEthS12 = swRow('ETH', 's12', 2880), swEthNone = swRow('ETH', 'none', 2880);
ok('BTC 2d none = -0.4255', !!swNone && Math.abs(swNone.mean + 0.4255) < 1e-3, swNone && swNone.mean);
ok('BTC 2d s12 = -0.4759', !!swS12 && Math.abs(swS12.mean + 0.4759) < 1e-3, swS12 && swS12.mean);
ok('BTC 2d s30+to120 = -0.3103', !!swS30to && Math.abs(swS30to.mean + 0.3103) < 1e-3, swS30to && swS30to.mean);
ok('熔断线取低反而更差（BTC 2d）', !!swNone && !!swS12 && swNone.mean > swS12.mean, swNone && swS12 ? swNone.mean + ' vs ' + swS12.mean : 'n/a');
ok('卡层超时才是改善来源（BTC 2d）', !!swNone && !!swS30to && swS30to.mean > swNone.mean, swNone && swS30to ? swNone.mean + ' vs ' + swS30to.mean : 'n/a');
ok('ETH 2d s12 = -0.6068', !!swEthS12 && Math.abs(swEthS12.mean + 0.6068) < 1e-3, swEthS12 && swEthS12.mean);
ok('ETH 低熔断线恶化 123%', !!swEthNone && !!swEthS12 && Math.abs(swEthS12.mean / swEthNone.mean - 2.23) < 0.05, swEthNone && swEthS12 ? (swEthS12.mean / swEthNone.mean).toFixed(3) : 'n/a');
const pureLines = ['none', 's12', 's20', 's30', 's50'].map((v) => swRow('BTC', v, 2880)).filter(Boolean);
ok('纯熔断线扫描 5 档齐全', pureLines.length === 5, pureLines.length);
ok('BTC 纯熔断扫描极差 < $0.06', pureLines.length === 5 && (Math.max(...pureLines.map((r) => r.mean)) - Math.min(...pureLines.map((r) => r.mean))) < 0.06, pureLines.length === 5 ? (Math.max(...pureLines.map((r) => r.mean)) - Math.min(...pureLines.map((r) => r.mean))).toFixed(4) : 'n/a');
ok('文中含 $9.00 熔断线', has('$9.00'));
ok('文中含 17.32% 可达行程', has('17.32%'));
ok('文中含 6.10% 可达行程', has('6.10%') || has('6.1%'));
ok('文中含 11.09% 可达行程', has('11.09%'));
ok('文中含触发率 0.11%', has('0.11%'));
ok('文中含 ETH 旧线恶化 −$0.6068', has('−$0.6068'));
ok('文中含上限效应 $0.05', has('$0.05') || has('0.055'));
ok('旧口径 $6.00 不得作为熔断线出现', !has('绝对浮亏熔断 | **$6.00**'));

// 7. inventory 变体数字（rows 是摊平数组，按 variant + horizon 过滤）
function invRow(coin, variant, horizon) {
  return inv.coins[coin].rows.find((r) => r.variant === variant && r.horizon === horizon) || null;
}
const base2880 = invRow('BTC', 'base', 2880);
const to120 = invRow('BTC', 'to120', 2880);
ok('base 2880 = -0.469', !!base2880 && Math.abs(base2880.mean + 0.4693) < 2e-3, base2880 && base2880.mean);
ok('to120 2880 改善', !!to120 && !!base2880 && to120.mean > base2880.mean, to120 && to120.mean);
ok('文中含 −$0.309', has('−$0.309'));
ok('文中含 −$0.097', has('−$0.097'));
ok('文中含 tf 收割塌陷 0.081', has('$0.081'));

// 8. 硬门槛与样本量
ok('文中含 13.5 天', has('13.5 天'));
ok('文中含 30 轮', has('30 轮'));
ok('文中含 12.8%', has('12.8%'));
ok('文中三窗口同时为正 = 0', has('**0**'));

// 9. 旧文档的错误口径不得出现
for (const bad of ['$4.44 张', '1,000 USDT 权益', '%每√h']) ok('不含旧口径 ' + bad, !has(bad));

// 10. 表格列数一致
const lines = doc.split('\n');
let tableIssues = 0, tables = 0;
for (let i = 0; i < lines.length; i++) {
  const cur = lines[i].trim(), nxt = (lines[i + 1] || '').trim();
  if (!cur.startsWith('|')) continue;
  if (!/^\|(\s*:?-{2,}:?\s*\|)+$/.test(nxt)) continue;
  tables++;
  // 转义的 \| 不是列分隔符，必须先剥掉再数
  const cols = cur.replace(/\\\|/g, '').split('|').length;
  let j = i;
  while (j < lines.length && lines[j].trim().startsWith('|')) {
    const t = lines[j].trim();
    const c = t.replace(/\\\|/g, '').split('|').length;
    if (c !== cols) { tableIssues++; checks.push('列数不一致 第' + (j + 1) + '行 期望' + cols + ' 实际' + c); }
    j++;
  }
}
ok('表格结构无问题', tableIssues === 0, String(tableIssues));

console.log('lines', lines.length, 'bytes', Buffer.byteLength(doc), 'tables', tables, 'tableIssues', tableIssues);
console.log('assertions pass=' + pass + ' fail=' + fail);
for (const c of checks) console.log(' ', c);
console.log(fail === 0 ? 'RESULT: PASS' : 'RESULT: FAIL');
process.exit(fail === 0 ? 0 : 1);
