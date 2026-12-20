// 45 分钟实时强平流分析：把 liq_stream.ndjson 折成分钟序列，与 1m K 线做同期分析
// 运行：node scripts/liquidation-lab/analyze-livestream.mjs
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const ctVal = { 'BTC-USDT-SWAP': 0.01, 'ETH-USDT-SWAP': 0.1 };

const rows = fs.readFileSync(path.join(DIR, 'liq_stream.ndjson'), 'utf8').trim().split('\n').map((l) => JSON.parse(l));
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return null; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return +(s[lo] + (s[hi] - s[lo]) * (i - lo)).toFixed(2); };
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };
const corr = (a, b) => { const ma = mean(a), mb = mean(b); let sab = 0, saa = 0, sbb = 0; for (let i = 0; i < a.length; i++) { sab += (a[i] - ma) * (b[i] - mb); saa += (a[i] - ma) ** 2; sbb += (b[i] - mb) ** 2; } return sab / Math.sqrt(saa * sbb); };

// 载入对应币种的 1m K 线（30d 文件里切出流覆盖的时间段）
function loadBars(sym) {
  // 近端 300 根（覆盖流的完整时间窗）+ 30d 文件（用于计算 1h RV 的回看窗口），按 ts 合并去重
  const load = (f) => {
    const fp = path.join(DIR, f);
    if (!fs.existsSync(fp)) return [];
    return fs.readFileSync(fp, 'utf8').trim().split('\n').map((l) => { const a = JSON.parse(l); return Array.isArray(a) ? { ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4], vq: +a[7] } : a; });
  };
  const m = new Map();
  for (const b of load(sym + '_kline_1m_30d.ndjson')) m.set(b.ts, b);
  for (const b of load(sym + '_kline_1m_recent.ndjson')) m.set(b.ts, b);
  return [...m.values()].sort((a, b) => a.ts - b.ts);
}

const out = { generatedAt: new Date().toISOString(), window: {}, bySymbol: {} };
const t0 = Math.min(...rows.map((r) => r.ts)), t1 = Math.max(...rows.map((r) => r.ts));
out.window = { fromIso: new Date(t0).toISOString(), toIso: new Date(t1).toISOString(), minutes: +((t1 - t0) / 60000).toFixed(1), rows: rows.length };

for (const sym of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const rs = rows.filter((r) => r.instId === sym);
  if (!rs.length) continue;
  const cv = ctVal[sym] || 0.01;
  const notional = rs.map((r) => r.sz * cv * r.bkPx);
  const minuteMap = new Map();
  for (let i = 0; i < rs.length; i++) {
    const m = Math.floor(rs[i].ts / 60000) * 60000;
    const e = minuteMap.get(m) || { n: 0, usd: 0, longUsd: 0, shortUsd: 0, maxUsd: 0, maxLoss: 0 };
    e.n++; e.usd += notional[i];
    if (rs[i].posSide === 'long') e.longUsd += notional[i]; else e.shortUsd += notional[i];
    e.maxUsd = Math.max(e.maxUsd, notional[i]);
    e.maxLoss = Math.max(e.maxLoss, Math.abs(rs[i].bkLoss || 0));
    minuteMap.set(m, e);
  }
  const mins = [...minuteMap.keys()].sort((a, b) => a - b);
  const mUsd = mins.map((m) => minuteMap.get(m).usd);
  const totalUsd = notional.reduce((a, b) => a + b, 0);
  const longUsd = rs.filter((r) => r.posSide === 'long').reduce((a, r) => a + r.sz * cv * r.bkPx, 0);

  // 与 1m K 线对齐：按分钟取 |r|、成交额、1h RV
  const bars = loadBars(sym);
  const idxOf = new Map(bars.map((b, i) => [Math.floor(b.ts / 60000) * 60000, i]));
  const ret = new Array(bars.length).fill(0);
  for (let i = 1; i < bars.length; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
  // 关键：对齐必须用「全部覆盖分钟」，不能只用「有爆仓的分钟」——后者天然筛掉了零爆仓分钟，会系统性高估相关性
  const allMins = [];
  for (let m = Math.floor(t0 / 60000) * 60000; m <= t1; m += 60000) allMins.push(m);
  const aligned = [];
  for (const m of allMins) {
    const i = idxOf.get(m);
    if (i == null || i < 60) continue;
    const usd = minuteMap.has(m) ? minuteMap.get(m).usd : 0;
    aligned.push({ m, usd, absRet: Math.abs(ret[i]) * 100, vol: bars[i].vq, rv1h: sd(ret.slice(i - 60, i)) * 100 });
  }
  const usdA = aligned.map((x) => x.usd), absA = aligned.map((x) => x.absRet), volA = aligned.map((x) => x.vol), rvA = aligned.map((x) => x.rv1h);
  const logUsd = usdA.map((x) => Math.log(1 + x));

  // 只保留两端同时存在的分钟，且以「全部覆盖分钟」为分母算「零爆仓分钟」
  const full = Math.round((t1 - t0) / 60000) + 1;
  const zeroShare = 1 - mins.length / full;

  out.bySymbol[sym] = {
    events: rs.length,
    minutesWithLiq: mins.length,
    coverageMinutes: full,
    zeroLiqMinuteShare: +zeroShare.toFixed(3),
    totalNotionalUsd: +totalUsd.toFixed(0),
    longShare: +(longUsd / totalUsd).toFixed(3),
    perEventUsd: { p50: q(notional, 0.5), p90: q(notional, 0.9), p99: q(notional, 0.99), max: +Math.max(...notional).toFixed(0) },
    perMinuteUsd: { p50: q(mUsd, 0.5), p90: q(mUsd, 0.9), p99: q(mUsd, 0.99), max: +Math.max(...mUsd).toFixed(0) },
    usdPerMinuteAvg: +(totalUsd / full).toFixed(0),
    corr: {
      minuteUsd_vs_abs1mRet: +corr(usdA, absA).toFixed(3),
      minuteUsd_vs_1hRV: +corr(usdA, rvA).toFixed(3),
      logUsd_vs_1hRV: +corr(logUsd, rvA).toFixed(3),
      minuteUsd_vs_vol: +corr(logUsd, volA.map((x) => Math.log(1 + x))).toFixed(3),
    },
    alignedMinutes: aligned.length,
    caveat: 'OKX 官方明示强平推送为抽样（每合约每秒最多一条），绝对量不可当总爆仓量用',
  };
}

fs.writeFileSync(path.join(DIR, 'liq-stream-45m.json'), JSON.stringify(out, null, 1));
console.log(JSON.stringify(out, null, 1));