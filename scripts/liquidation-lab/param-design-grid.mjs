// 双向网格马丁参数表（100 USDT 预算）。张数以 lotSz 为步长：BTC-USDT-SWAP 每张 = 0.01 BTC，
// 即 1 张 ≈ $443.5 @ $44,350；最小下单 0.01 张 = $4.435。ETH 每张 = 0.1 ETH ≈ $139.34，最小 0.01 张 = $1.393。
// 运行：node scripts/liquidation-lab/param-design-grid.mjs
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const EQ = 100, FEE = 0.0005, MMR = 0.005;
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));
const rlot = (x) => +x.toFixed(2);

const COINS = {
  'BTC-USDT-SWAP': { ctVal: 0.01, lotSz: 0.01, px: 44350 },
  'ETH-USDT-SWAP': { ctVal: 0.1, lotSz: 0.01, px: 1393.4 },
};
const CFG = [
  { id: 'G-A', note: '推荐 / cap30% / L3 / step3% / tp1.5%', capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
  { id: 'G-B', note: '密网 / cap30% / L3 / step2% / tp1.5%', capPct: 30, L: 3, step: 2.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
  { id: 'G-C', note: '薄利 / cap30% / L3 / step3% / tp1.0%', capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.0, lev: 5, stopPct: 12 },
  { id: 'G-D', note: '激进 / cap45% / L3 / step3% / tp1.5%', capPct: 45, L: 3, step: 3.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
  { id: 'G-E', note: '对照 / cap30% / L6 / step2% / tp1.5%', capPct: 30, L: 6, step: 2.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
];

const out = { generatedAt: new Date().toISOString(), eq: EQ, fee: FEE, mmr: MMR, note: 'lotSz=0.01 张；两侧合计保证金不得超过 capUsd', configs: CFG, coins: {} };

for (const [sym, spec] of Object.entries(COINS)) {
  const perContract = spec.ctVal * spec.px;
  const minNotional = spec.lotSz * perContract;
  const res = { spec, perContract: r2(perContract), minNotional: r3(minNotional), byConfig: [] };
  for (const c of CFG) {
    const capUsd = (EQ * c.capPct) / 100;
    const maxTwoSideNotional = capUsd * c.lev;
    const perSideBudget = maxTwoSideNotional / 2;
    const w = Array.from({ length: c.L }, (_, i) => c.scale ** i);
    const W = w.reduce((a, b) => a + b, 0);
    const n1Ideal = perSideBudget / W;
    // 首仓向下取整到 lotSz，后续层按倍数向上取整（保住倍数关系），再回检总保证金
    let lots = [Math.max(spec.lotSz, Math.floor(n1Ideal / perContract / spec.lotSz) * spec.lotSz)];
    for (let i = 1; i < c.L; i++) lots.push(Math.max(spec.lotSz, Math.ceil((lots[0] * w[i]) / spec.lotSz - 1e-9) * spec.lotSz));
    lots = lots.map(rlot);
    let notionals = lots.map((l) => l * perContract);
    let perSideNotional = notionals.reduce((a, b) => a + b, 0);
    let margin = (2 * perSideNotional) / c.lev;
    // 若超 cap，逐层砍掉最外层直到装得下（保证参数表可执行）
    let filled = lots.length, trimmed = 0;
    while (margin > capUsd + 1e-9 && filled > 1) {
      filled--; trimmed++;
      notionals = notionals.slice(0, filled);
      perSideNotional = notionals.reduce((a, b) => a + b, 0);
      margin = (2 * perSideNotional) / c.lev;
    }
    const fits = margin <= capUsd + 1e-9;
    const trigLong = Array.from({ length: filled }, (_, i) => spec.px * (1 - c.step / 100) ** i);
    const trigShort = Array.from({ length: filled }, (_, i) => spec.px * (1 + c.step / 100) ** i);
    const sumQtyL = notionals.reduce((a, n, i) => a + n / trigLong[i], 0);
    const avgL = perSideNotional / sumQtyL;
    const sumQtyS = notionals.reduce((a, n, i) => a + n / trigShort[i], 0);
    const avgS = perSideNotional / sumQtyS;
    const tpL = avgL * (1 + c.tp / 100), tpS = avgS * (1 - c.tp / 100);
    const liqL = avgL * (1 - 1 / c.lev + MMR);
    const gainPerSide = perSideNotional * (c.tp / 100);
    const feeRound = perSideNotional * FEE * 2;
    // 逐层：价格停在第 k 个多头触发价时，两侧合计浮亏
    const dd = [];
    for (let k = 0; k < filled; k++) {
      const p = trigLong[k];
      let Ln = 0, Lq = 0;
      for (let i = 0; i <= k; i++) { Ln += notionals[i]; Lq += notionals[i] / trigLong[i]; }
      let Sn = notionals[0], Sq = notionals[0] / spec.px;
      const uL = Ln * (p * (Lq / Ln) - 1);
      const uS = Sn * (1 - p * (Sq / Sn));
      dd.push({ layer: k + 1, price: r2(p), movePct: r3((p / spec.px - 1) * 100), pnl: r2(uL + uS), pctOfCap: r2(((uL + uS) / capUsd) * 100), pctOfEq: r2(((uL + uS) / EQ) * 100) });
    }
    // 上侧对称（价格上行）：空侧加仓、多侧单层
    const ddUp = [];
    for (let k = 0; k < filled; k++) {
      const p = trigShort[k];
      let Sn = 0, Sq = 0;
      for (let i = 0; i <= k; i++) { Sn += notionals[i]; Sq += notionals[i] / trigShort[i]; }
      let Ln = notionals[0], Lq = notionals[0] / spec.px;
      const uS = Sn * (1 - p * (Sq / Sn));
      const uL = Ln * (p * (Lq / Ln) - 1);
      ddUp.push({ layer: k + 1, price: r2(p), movePct: r3((p / spec.px - 1) * 100), pnl: r2(uL + uS), pctOfCap: r2(((uL + uS) / capUsd) * 100) });
    }
    const stopUsd = (c.stopPct / 100) * capUsd;
    res.byConfig.push({
      id: c.id, note: c.note, capPct: c.capPct, capUsd, lev: c.lev, requestedL: c.L, L: filled, trimmed, step: c.step, scale: c.scale, tp: c.tp, stopPct: c.stopPct,
      W: r2(W), budgetPerSide: r2(perSideBudget), n1Ideal: r2(n1Ideal), lots, notionals: notionals.map(r2),
      n1: r2(notionals[0]), quantErrPct: r2((notionals[0] / n1Ideal - 1) * 100),
      effScale: notionals.slice(1).map((n, i) => r2(n / notionals[i])),
      perSideNotional: r2(perSideNotional), twoSideNotional: r2(2 * perSideNotional), margin: r2(margin),
      marginPctOfEq: r2((margin / EQ) * 100), fits, headroomUsd: r2(capUsd - margin),
      trigLong: trigLong.map(r2), trigShort: trigShort.map(r2), avgL: r2(avgL), avgS: r2(avgS),
      tpL: r2(tpL), tpS: r2(tpS), liqPx: r2(liqL), liqDistPct: r2((liqL / spec.px - 1) * 100),
      gainPerSide: r2(gainPerSide), feeRound: r2(feeRound), netPerSide: r2(gainPerSide - feeRound),
      stopUsd: r2(stopUsd), ddDown: dd, ddUp,
      stopLayerDown: (dd.find((x) => x.pctOfCap <= -c.stopPct) || {}).layer || null,
      stopLayerUp: (ddUp.find((x) => x.pctOfCap <= -c.stopPct) || {}).layer || null,
    });
  }
  out.coins[sym] = res;
}
fs.writeFileSync(path.join(DIR, 'param-design-grid.json'), JSON.stringify(out, null, 1));

for (const [sym, res] of Object.entries(out.coins)) {
  console.log(`=== ${sym}  1张=$${res.perContract}  最小下单 $${res.minNotional}`);
  for (const x of res.byConfig) {
    console.log(`\n[${x.id}] ${x.note}`);
    console.log(`  cap $${x.capUsd} lev ${x.lev}x 请求L${x.requestedL} 实挂L${x.L}${x.trimmed ? ' (砍掉' + x.trimmed + '层)' : ''} step ${x.step}% scale ${x.scale} tp ${x.tp}% 熔断 -${x.stopPct}%`);
    console.log(`  单侧预算 $${x.budgetPerSide} n1Ideal $${x.n1Ideal} -> n1 $${x.n1} (${x.quantErrPct}%) 张数 [${x.lots}] 名义 [${x.notionals}] 实效倍数 [${x.effScale}]`);
    console.log(`  单侧满层 $${x.perSideNotional} 两侧 $${x.twoSideNotional} 保证金 $${x.margin} (${x.marginPctOfEq}% eq) fits=${x.fits} 余量 $${x.headroomUsd}`);
    console.log(`  多触发 [${x.trigLong}]`);
    console.log(`  空触发 [${x.trigShort}]`);
    console.log(`  多均价 ${x.avgL} 多止盈 ${x.tpL} | 空均价 ${x.avgS} 空止盈 ${x.tpS} | 强平 ${x.liqPx} (${x.liqDistPct}%)`);
    console.log(`  单侧止盈毛利 $${x.gainPerSide} 双边费 $${x.feeRound} 净 $${x.netPerSide} | 熔断线 $${x.stopUsd}`);
    console.log('  下行逐层: ' + x.ddDown.map((d) => `L${d.layer}@${d.price}(${d.movePct}%) ${d.pnl}/${d.pctOfCap}%`).join(' | ') + ' => 熔断于 L' + x.stopLayerDown);
    console.log('  上行逐层: ' + x.ddUp.map((d) => `L${d.layer}@${d.price}(+${d.movePct}%) ${d.pnl}/${d.pctOfCap}%`).join(' | ') + ' => 熔断于 L' + x.stopLayerUp);
  }
}