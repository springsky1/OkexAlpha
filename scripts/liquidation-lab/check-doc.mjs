// markdown 结构校验：表格分隔行、列数一致（忽略转义 \|）、反引号配对。
// 运行：node scripts/liquidation-lab/check-doc.mjs [可选：文档路径]
import fs from 'node:fs';
const DOC = process.argv[2] || 'docs/MARTINGALE-GRID-100U-TEST-PLAN.md';
const t = fs.readFileSync(DOC, 'utf8').split('\n');
const SEP = /^\|(\s*:?-{2,}:?\s*\|)+$/;
const countCols = (s) => s.replace(/\\\|/g, '').split('|').length - 2;
let bad = 0, blocks = 0, inCode = false, prevTable = false;
const rows = [];
for (let i = 0; i < t.length; i++) {
  const raw = t[i], L = raw.trim();
  if (L.startsWith('```')) { inCode = !inCode; prevTable = false; continue; }
  if (inCode) continue;
  if (L.startsWith('|')) {
    if (!prevTable) { rows.length = 0; blocks++; }
    const cols = countCols(L);
    rows.push({ n: i + 1, c: cols, sep: SEP.test(L.replace(/\s/g, '')) });
    prevTable = true;
    if (rows.length === 2 && !rows[1].sep) { console.log('NO-SEPARATOR block at line', rows[0].n); bad++; }
    if (rows.length > 2 && rows[1].sep && cols !== rows[0].c) {
      console.log('COL-MISMATCH line', i + 1, 'header', rows[0].c, 'this', cols); bad++;
    }
  } else prevTable = false;
  if (!inCode && (L.match(/`/g) || []).length % 2 !== 0) { console.log('ODD-BACKTICK line', i + 1, L.slice(0, 70)); bad++; }
}
console.log('lines', t.length, 'tables', blocks, 'issues', bad);
process.exit(bad === 0 ? 0 : 1);
