import fs from 'node:fs';
const bars = fs.readFileSync('reports/liquidation-lab/BTC-USDT-SWAP_kline_1m_30d.ndjson','utf8').trim().split('\n').map((l)=>{const a=JSON.parse(l);return {ts:a[0],o:a[1],h:a[2],l:a[3],c:a[4]};});
console.log('n',bars.length,'first',bars[0],'last',bars[bars.length-1]);
const rets=[];for(let i=1;i<bars.length;i++)rets.push(Math.log(+bars[i].c- +bars[i-1].c));
console.log('rets sample', rets.slice(0,3), 'nan', rets.filter(Number.isNaN).length);
const r2=[];for(let i=1;i<bars.length;i++)r2.push(Math.log(+bars[i].c/ +bars[i-1].c));
console.log('logret sample',r2.slice(0,5),'sd',Math.sqrt(r2.reduce((s,x)=>s+x*x,0)/r2.length));
