// 独立复核：用另一套实现重算 P1/P2/P3，与文档表格逐项比对
import fs from 'node:fs';
const EQ = 1000, PX = 44350, ctVal = 0.01, lotSz = 0.01, MMR = 0.005, FEE = 0.0005;
const presets = {
  P1: { capPct: 6, lev: 3, L: 5, step: 1.5, scale: 1.3, tp: 1.2 },
  P2: { capPct: 8, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5 },
  P3: { capPct: 10, lev: 8, L: 8, step: 1.5, scale: 1.5, tp: 1.5 },
};
const out = {};
for (const [k, P] of Object.entries(presets)) {
  const capUsd = EQ * P.capPct / 100;
  const w = Array.from({ length: P.L }, (_, i) => P.scale ** i);
  const wsum = w.reduce((a, b) => a + b, 0);
  const n1 = capUsd * P.lev / wsum;
  const theo = w.map((x) => n1 * x);
  // 按张数取整
  const contracts = theo.map((n) => { const raw = n / (PX * ctVal); return Math.ceil(raw / lotSz) * lotSz; });
  const notional = contracts.map((c) => c * ctVal * PX);
  const margin = notional.map((n) => n / P.lev);
  const trig = contracts.map((_, i) => PX * (1 - P.step / 100) ** i);
  const avg = notional.reduce((a, b) => a + b, 0) / notional.reduce((s, n, i) => s + n / trig[i], 0);
  const tpPx = avg * (1 + P.tp / 100);
  const liqPx = avg * (1 - 1 / P.lev + MMR);
  const grossTp = notional.reduce((a, b) => a + b, 0) * (P.tp / 100);
  const netTp = grossTp - notional.reduce((a, b) => a + b, 0) * FEE * 2;
  // 逐层浮亏占上限%
  const layerDD = contracts.map((_, k) => { const nn = notional.slice(0, k + 1).reduce((a, b) => a + b, 0);
    const avgK = nn / notional.slice(0, k + 1).reduce((s, n, i) => s + n / trig[i], 0);
    const dd = nn * (trig[k] / avgK - 1); return +(dd / capUsd * 100).toFixed(1); });
  out[k] = { wsum: +wsum.toFixed(2), n1Theo: +n1.toFixed(2), n1: +notional[0].toFixed(2), contracts, notionalSum: +notional.reduce((a,b)=>a+b,0).toFixed(2),
    marginSum: +margin.reduce((a,b)=>a+b,0).toFixed(2), marginPct: +(margin.reduce((a,b)=>a+b,0)/EQ*100).toFixed(2),
    trig: trig.map((t) => +t.toFixed(1)), avg: +avg.toFixed(1), tpPx: +tpPx.toFixed(1), liqPx: +liqPx.toFixed(1),
    liqDistFromFirstPct: +((liqPx / PX - 1) * 100).toFixed(2), netTp: +netTp.toFixed(2),
    feeOnMarginPct: +((notional.reduce((a,b)=>a+b,0)*FEE*2)/margin.reduce((a,b)=>a+b,0)*100).toFixed(2),
    maxRoundLoss: +(-margin.reduce((a,b)=>a+b,0)).toFixed(2), layerDDPct: layerDD,
    scale15NotionalRatio: P.L === 6 ? +((1.5**6 - 1) / (1.5 - 1) * 1.0).toFixed(2) : null };
}
console.log(JSON.stringify(out, null, 1));
