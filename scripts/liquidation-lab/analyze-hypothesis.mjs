// 假设验证：爆仓激增 ⇒ 波动率抬升？
// 输入：30d 1m K线（deep-1m.mjs 产物）、实时强平流（live-liq-capture.mjs 产物）
// 输出：控制台报告 + reports/liquidation-lab/hypothesis.json
import fs from 'node:fs';
import path from 'node:path';

const DIR = path.resolve('reports/liquidation-lab');
const rd = (f) => fs.readFileSync(path.join(DIR, f), 'utf8').trim().split('\n').map((l) => JSON.parse(l));

const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return NaN; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };
const corr = (x, y) => { const n = Math.min(x.length, y.length); const a = x.slice(0, n), b = y.slice(0, n); const ma = mean(a), mb = mean(b);
  let sab = 0, saa = 0, sbb = 0; for (let i = 0; i < n; i++) { sab += (a[i] - ma) * (b[i] - mb); saa += (a[i] - ma) ** 2; sbb += (b[i] - mb) ** 2; } return sab / Math.sqrt(saa * sbb); };
const pctlOf = (arr, v) => { const s = arr.filter(Number.isFinite).sort((a, b) => a - b); let k = 0; while (k < s.length && s[k] < v) k++; return k / s.length; };

// ---------- ADX (Wilder, period 14) ----------
function adx(bars, period = 14) {
  if (bars.length < period * 3) return NaN;
  let atr = 0, pdm = 0, ndm = 0;
  const dx = [];
  for (let i = 1; i < bars.length; i++) {
    const up = bars[i].h - bars[i - 1].h, dn = bars[i - 1].l - bars[i].l;
    const pd = up > dn && up > 0 ? up : 0;
    const nd = dn > up && dn > 0 ? dn : 0;
    const tr = Math.max(bars[i].h - bars[i].l, Math.abs(bars[i].h - bars[i - 1].c), Math.abs(bars[i].l - bars[i - 1].c));
    if (i <= period) { atr += tr; pdm += pd; ndm += nd; if (i === period) { atr /= period; pdm /= period; ndm /= period; } continue; }
    atr = (atr * (period - 1) + tr) / period;
    pdm = (pdm * (period - 1) + pd) / period;
    ndm = (ndm * (period - 1) + nd) / period;
    const pdi = atr > 0 ? 100 * pdm / atr : 0, ndi = atr > 0 ? 100 * ndm / atr : 0;
    const sum = pdi + ndi;
    dx.push(sum > 0 ? 100 * Math.abs(pdi - ndi) / sum : 0);
  }
  if (dx.length < period) return NaN;
  let a = mean(dx.slice(0, period));
  for (let i = period; i < dx.length; i++) a = (a * (period - 1) + dx[i]) / period;
  return a;
}

const results = {};
const events20 = [];

for (const inst of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const bars = rd(inst + '_kline_1m_30d.ndjson');
  const ccy = inst.split('-')[0];
  const n = bars.length;
  const ret = new Array(n).fill(0);
  for (let i = 1; i < n; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
  const absRet = ret.map((x) => Math.abs(x) * 100);
  const volUsd = bars.map((b) => b.vq);

  // 30d RV 基线：1H 滚动（60 根 1m）
  const rv1h = [];
  for (let i = 60; i <= n; i++) rv1h.push(sd(ret.slice(i - 60, i)) * 100);
  const rvP = { p50: q(rv1h, 0.5), p90: q(rv1h, 0.9), p95: q(rv1h, 0.95), p99: q(rv1h, 0.99) };

  // 滚动 60m 成交额中位数（去趋势用）
  const med60 = new Array(n).fill(NaN);
  for (let i = 60; i < n; i++) med60[i] = q(volUsd.slice(i - 60, i), 0.5);
  const volRatio = bars.map((b, i) => (Number.isFinite(med60[i]) && med60[i] > 0 ? volUsd[i] / med60[i] : NaN));

  // ---- 强平代理：1m bar 上 |r| 与 成交额 同时极端 ----
  const thrAbs = q(absRet.slice(1), 0.995);   // |r| 30d P99.5
  const thrVol = q(volRatio.filter(Number.isFinite), 0.99);
  const isProxy = bars.map((b, i) => i > 60 && absRet[i] >= thrAbs && volRatio[i] >= thrVol);

  // ---- 事件研究：代理事件前后的 RV ----
  const fwd = [], pre = [], fwd4h = [], eventIdx = [];
  for (let i = 120; i < n - 240; i++) {
    if (!isProxy[i]) continue;
    eventIdx.push(i);
    pre.push(sd(ret.slice(i - 60, i)) * 100);
    fwd.push(sd(ret.slice(i, i + 60)) * 100);
    fwd4h.push(sd(ret.slice(i, i + 240)) * 100);
  }
  const rvJump = fwd.map((v, i) => v / pre[i]);
  const hit = fwd.map((v, i) => (v > pre[i] * 1.5 && v > rvP.p90 ? 1 : 0));
  // 对照：随机时刻（同分布抽样）
  const ctrlPre = [], ctrlFwd = [];
  for (let i = 120; i < n - 240; i += 37) { ctrlPre.push(sd(ret.slice(i - 60, i)) * 100); ctrlFwd.push(sd(ret.slice(i, i + 60)) * 100); }
  const ctrlJump = ctrlFwd.map((v, i) => v / ctrlPre[i]);

  // ---- 领先滞后：成交额激增 (proxy 计数) vs RV ----
  // 用 5m 聚合：liqNotionalProxy = Σ volUsd * |r| 作为"被迫成交额"下界代理
  const b5 = [];
  for (let i = 0; i + 5 <= n; i += 5) {
    const s = ret.slice(i, i + 5);
    b5.push({ ts: bars[i].ts, rv: sd(s) * 100, forced: bars.slice(i, i + 5).reduce((acc, b, k) => acc + (volUsd[i + k] * Math.abs(ret[i + k])), 0), vol: bars.slice(i, i + 5).reduce((a, b) => a + b.vq, 0) });
  }
  const lagTab = [];
  for (let L = -12; L <= 12; L++) {
    const a = [], b2 = [];
    for (let i = 0; i < b5.length; i++) { const j = i + L; if (j < 0 || j >= b5.length) continue; a.push(b5[j].forced); b2.push(b5[i].rv); }
    lagTab.push({ lag5m: L, r: +corr(a, b2).toFixed(3) });
  }

  // ---- 阈值扫描：代理强度分位 → 未来 1h RV 抬升概率 ----
  const scan = [];
  const sortedForced = b5.map((x) => x.forced).filter(Number.isFinite).sort((a, b) => a - b);
  for (const p of [0.5, 0.75, 0.9, 0.95, 0.99]) {
    const th = q(sortedForced, p);
    let hits = 0, tot = 0, rvAfter = [];
    for (let i = 0; i < b5.length - 13; i++) {
      if (b5[i].forced < th) continue;
      tot++;
      const preRv = sd(b5.slice(Math.max(0, i - 12), i).flatMap((x) => [x.rv])) * 1; // 近似：5m RV 均值
      const afterRv = mean(b5.slice(i, i + 12).map((x) => x.rv));
      const beforeRv = mean(b5.slice(Math.max(0, i - 12), i).map((x) => x.rv));
      rvAfter.push(afterRv);
      if (afterRv > beforeRv * 1.3 && afterRv > rvP.p90) hits++;
    }
    scan.push({ pctl: p, thresholdUsd: Math.round(th), events: tot, hitRate: tot ? +(hits / tot).toFixed(3) : null, medianFwdRv: rvAfter.length ? +q(rvAfter, 0.5).toFixed(2) : null });
  }

  // ---- ADX 现状（5m） ----
  const bars5 = [];
  for (let i = 0; i + 5 <= n; i += 5) {
    const s = bars.slice(i, i + 5);
    bars5.push({ ts: s[0].ts, o: s[0].o, h: Math.max(...s.map((x) => x.h)), l: Math.min(...s.map((x) => x.l)), c: s[4].c });
  }
  const adx5 = adx(bars5.slice(-500), 14);

  results[ccy] = {
    inst, bars: n, from: new Date(bars[0].ts).toISOString(), to: new Date(bars[n - 1].ts).toISOString(),
    rv1hBaseline: { p50: +rvP.p50.toFixed(2), p90: +rvP.p90.toFixed(2), p95: +rvP.p95.toFixed(2), p99: +rvP.p99.toFixed(2) },
    proxyThreshold: { absRetPct: +thrAbs.toFixed(3), volRatio: +thrVol.toFixed(2), events: eventIdx.length, perDay: +(eventIdx.length / (n / 1440)).toFixed(1) },
    eventStudy: {
      n: fwd.length,
      preRvMed: +q(pre, 0.5).toFixed(2), postRvMed: +q(fwd, 0.5).toFixed(2),
      jumpRatioMed: +q(rvJump, 0.5).toFixed(2), jumpRatioP90: +q(rvJump, 0.9).toFixed(2),
      hitRateVolExpand: fwd.length ? +(hit.reduce((a, b) => a + b, 0) / fwd.length).toFixed(3) : null,
      controlJumpMed: +q(ctrlJump, 0.5).toFixed(2),
      fwd4hMed: +q(fwd4h, 0.5).toFixed(2),
    },
    leadLag5m: lagTab,
    thresholdScan: scan,
    adx5m: Number.isFinite(adx5) ? +adx5.toFixed(1) : null,
  };
  events20.push(...eventIdx.map((i) => ({ ccy, ts: bars[i].ts, absRetPct: +absRet[i].toFixed(3), volRatio: +volRatio[i].toFixed(1), fwdRv: +sd(ret.slice(i, i + 60)) * 100 })));
}

// ---------- 实时强平流（分钟聚合） ----------
let live = null;
try {
  const rows = rd('liq_stream.ndjson');
  const byMin = new Map();
  for (const r of rows) {
    if (r.family !== 'BTC-USDT') continue;
    const m = Math.floor(r.ts / 60000) * 60000;
    const notional = r.sz * 0.01 * r.bkPx;
    byMin.set(m, (byMin.get(m) ?? 0) + notional);
  }
  const mins = [...byMin.entries()].sort((a, b) => a[0] - b[0]);
  const bars = rd('BTC-USDT-SWAP_kline_1m_30d.ndjson');
  const byTs = new Map(bars.map((b) => [b.ts, b]));
  const aligned = mins.map(([ts, liq]) => ({ ts, liq, bar: byTs.get(ts) })).filter((x) => x.bar);
  live = {
    events: rows.length, minutes: mins.length,
    window: mins.length ? new Date(mins[0][0]).toISOString() + ' ~ ' + new Date(mins[mins.length - 1][0]).toISOString() : null,
    totalNotionalUsd: Math.round(mins.reduce((a, b) => a + b[1], 0)),
    maxMinuteNotionalUsd: Math.round(Math.max(...mins.map((m) => m[1]))),
    minuteNotionalP50: Math.round(q(mins.map((m) => m[1]), 0.5)),
    minuteNotionalP90: Math.round(q(mins.map((m) => m[1]), 0.9)),
    alignedMinutes: aligned.length,
    corrLiqVsAbsRet: aligned.length > 5 ? +corr(aligned.map((x) => x.liq), aligned.map((x) => Math.abs(Math.log(x.bar.c / x.bar.o)) * 100)).toFixed(3) : null,
    corrLiqVsVolUsd: aligned.length > 5 ? +corr(aligned.map((x) => x.liq), aligned.map((x) => x.bar.vq)).toFixed(3) : null,
    buyShare: rows.filter((r) => r.posSide === 'long').length / Math.max(1, rows.length),
  };
} catch (e) { live = { error: String(e && e.message || e) }; }

const out = { generatedAt: new Date().toISOString(), results, live, sampleEvents: events20.slice(0, 15) };
fs.writeFileSync(path.join(DIR, 'hypothesis.json'), JSON.stringify(out, null, 1));
console.log(JSON.stringify(out, null, 1));
