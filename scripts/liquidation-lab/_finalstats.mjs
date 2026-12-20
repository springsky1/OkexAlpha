import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const j = (f) => JSON.parse(fs.readFileSync(path.join(DIR, f), 'utf8'));
const out = {};
// backfill coverage
try {
  const bf = fs.readFileSync(path.join(DIR, 'BTC-USDT_liq_backfill.ndjson'), 'utf8').trim().split('\n').filter(Boolean);
  const rows = bf.map((l) => JSON.parse(l));
  const ts = rows.map((r) => r.ts || r.time).filter(Boolean).map(Number).sort((a, b) => a - b);
  out.backfill = { n: rows.length, first: new Date(ts[0]).toISOString(), last: new Date(ts[ts.length - 1]).toISOString(), spanMin: +((ts[ts.length - 1] - ts[0]) / 60000).toFixed(0) };
} catch (e) { out.backfill = String(e.message); }
try { out.backfillMeta = j('liq_backfill_meta.json'); } catch {}
// live stream
try {
  const st = fs.readFileSync(path.join(DIR, 'liq_stream.ndjson'), 'utf8').trim().split('\n').filter(Boolean).map((l) => JSON.parse(l));
  const ts = st.map((r) => r.ts).sort((a, b) => a - b);
  const byCoin = {};
  for (const r of st) byCoin[r.instId || r.instFamily || 'x'] = (byCoin[r.instId || r.instFamily || 'x'] || 0) + 1;
  out.stream = { n: st.length, first: new Date(ts[0]).toISOString(), last: new Date(ts[ts.length - 1]).toISOString(), spanMin: +((ts[ts.length - 1] - ts[0]) / 60000).toFixed(1), byCoin };
} catch (e) { out.stream = String(e.message); }
const hyp = j('hypothesis.json'); out.hypKeys = Object.keys(hyp);
const h2 = j('hypothesis-supp.json'); out.h2Keys = Object.keys(h2);
const dm = j('decision-metrics.json'); out.dmKeys = Object.keys(dm);
const pd = j('param-design-v2.json'); out.pdKeys = Object.keys(pd);
const g = j('montecarlo-gated.json'); out.gKeys = Object.keys(g);
console.log(JSON.stringify(out, null, 1));
