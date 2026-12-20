
// 马丁参数：由「单币敞口上限」反解首仓，再由层距 sigma 化决定网格
// 口径：全仓(cross) 单向；逐层递推触发；保证金=名义/杠杆；mmr=0.5%
function sumScale(L, s) { let t = 0; for (let i = 0; i < L; i++) t += Math.pow(s, i); return t; }
function plan({ inst, eq, capPct, lev, L, stepPct, scale, tpPct, mmr = 0.005, ctVal, px, minSz, lotSz, takerFee = 0.0005 }) {
  const capMargin = eq * capPct / 100;
  const initMargin = capMargin / sumScale(L, scale);
  const initNotional = initMargin * lev;
  const layers = [];
  let prevPx = px, qty = 0, notional = 0, margin = 0;
  for (let n = 1; n <= L; n++) {
    const nMatarget = initNotional * Math.pow(scale, n - 1);
    let c = nMatarget / (px * ctVal);
    c = Math.max(minSz, Math.floor(c / lotSz) * lotSz);
    const trig = n === 1 ? px : prevPx * (1 - stepPct / 100);
    const nNot = c * trig * ctVal, nMgn = nNot / lev;
    layers.push({ n, trig: +trig.toFixed(6), contracts: +c.toFixed(4), notional: +nNot.toFixed(2), margin: +nMgn.toFixed(2) });
    qty += c * ctVal; notional += nNot; margin += nMgn; prevPx = trig;
  }
  const avg = notional / qty;
  const liqPx = avg * (1 - 1 / lev + mmr);
  const tpPx = avg * (1 + tpPct / 100);
  const lastPx = layers[L - 1].trig;
  return { inst, capPct, lev, L, stepPct, scale, tpPct,
    initNotional: +layers[0].notional.toFixed(2), initMargin: +layers[0].margin.toFixed(2),
    totalNotional: +notional.toFixed(2), totalMargin: +margin.toFixed(2), marginPct: +(margin / eq * 100).toFixed(2),
    notionalMultiple: +(notional / layers[0].notional).toFixed(2),
    avg: +avg.toFixed(6), liqPx: +liqPx.toFixed(6),
    dLiqFirst: +((liqPx / px - 1) * 100).toFixed(2), dLiqAvg: +((liqPx / avg - 1) * 100).toFixed(2),
    tpPx: +tpPx.toFixed(6), tpVsLastPct: +((tpPx / lastPx - 1) * 100).toFixed(2),
    worstLossUsd: +margin.toFixed(2), worstPct: +(margin / eq * 100).toFixed(2),
    feeRt: +(notional * takerFee * 2).toFixed(2), feePctMargin: +(notional * takerFee * 2 / margin * 100).toFixed(3),
    layers };
}
const eq = 1000;
// sigma 化层距：step = k × σ1h(%), 取 σ1h 的候选值
const SIG = [0.6, 1.2, 2.0, 3.0];
console.log('## A. 层距 sigma 化：给定 σ1h，k 取 0.8/1.0/1.5 时的层距');
console.log('| σ1h(%) | k=0.8 | k=1.0 | k=1.5 | 6层累计逆向幅度(k=1.0) |');
console.log('|---|---|---|---|---|');
for (const s of SIG) {
  const st = (k) => +(k * s).toFixed(2);
  console.log('| ' + s + ' | ' + st(0.8) + '% | ' + st(1.0) + '% | ' + st(1.5) + '% | ' + (1.0 * s * 5).toFixed(1) + '% |');
}
console.log('');
console.log('## B. 三档预设（权益 1000 USDT，全仓，BTC/ETH ctVal 0.01/0.1）');
const presets = [
  { name: 'P1 保守', capPct: 6, lev: 3, L: 5, stepPct: 1.5, scale: 1.3, tpPct: 1.2 },
  { name: 'P2 标准', capPct: 8, lev: 5, L: 6, stepPct: 2.0, scale: 1.4, tpPct: 1.5 },
  { name: 'P3 激进', capPct: 10, lev: 8, L: 8, stepPct: 1.5, scale: 1.5, tpPct: 1.5 },
];
const cases = [
  { inst: 'BTC-USDT-SWAP', px: 44000, ctVal: 0.01, minSz: 0.01, lotSz: 0.01 },
  { inst: 'ETH-USDT-SWAP', px: 1450, ctVal: 0.1, minSz: 0.01, lotSz: 0.01 },
  { inst: 'FIL-USDT-SWAP', px: 0.8077, ctVal: 0.1, minSz: 1, lotSz: 1 },
];
console.log('| 预设 | 标的 | 敞口上限 | 杠杆 | 层数 | 层距 | 倍数 | 止盈 | 首仓名义$ | 满层名义$ | 倍数 | 满层保证金$ | 占权益 | 均价 | 强平价 | 距首仓 | 距均价 | 止盈距最外层 | 满层全损$ | 双边费$ | 费/保证金 |');
console.log('|' + new Array(22).fill('---').join('|') + '|');
for (const p of presets) for (const c of cases) {
  const r = plan({ ...c, eq, ...p });
  const s = r.layers.reduce((a, x) => a + x.margin, 0);
  if (Math.abs(s - r.totalMargin) > 0.06) throw new Error('层保证金求和不符 ' + p.name + c.inst);
  if (!(r.liqPx < r.avg)) throw new Error('强平价必须低于均价');
  if (r.marginPct > p.capPct * 1.02) throw new Error('满层保证金超单币上限');
  console.log('| ' + [p.name, r.inst, r.capPct + '%', r.lev + 'x', r.L, r.stepPct + '%', 'x' + r.scale, r.tpPct + '%',
    r.initNotional, r.totalNotional, r.notionalMultiple + 'x', r.totalMargin, r.marginPct + '%',
    r.avg, r.liqPx, r.dLiqFirst + '%', r.dLiqAvg + '%', r.tpVsLastPct + '%', r.worstLossUsd, r.feeRt, r.feePctMargin + '%'].join(' | ') + ' |');
}
console.log('');
console.log('## C. P2 的逐层表（BTC）');
console.log(JSON.stringify(plan({ ...cases[0], eq, ...presets[1] }).layers));
console.log('## C. P2 的逐层表（FIL）');
console.log(JSON.stringify(plan({ ...cases[2], eq, ...presets[1] }).layers));
console.log('');
console.log('## D. 100U 小资金变体（目标预算 100 USDT）');
for (const p of [{ name: 'P0-100U', capPct: 8, lev: 5, L: 6, stepPct: 2.0, scale: 1.4, tpPct: 1.5 }]) {
  const r = plan({ ...cases[0], eq: 100, ...p });
  console.log(p.name + ' BTC: 首仓名义$' + r.initNotional + ' 满层名义$' + r.totalNotional + ' 满层保证金$' + r.totalMargin +
    ' 距首仓强平' + r.dLiqFirst + '% 满层全损$' + r.worstLossUsd + ' 双边费$' + r.feeRt + '(' + r.feePctMargin + '%保证金)' +
    ' 首仓张数=' + r.layers[0].contracts);
  console.log('  layers=' + JSON.stringify(r.layers));
}
