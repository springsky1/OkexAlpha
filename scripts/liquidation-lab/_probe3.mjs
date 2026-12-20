const BASE='https://www.okx.com';
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function get(p){ const r=await fetch(BASE+p,{headers:{accept:'application/json'}}); const t=await r.text(); let j=null; try{j=JSON.parse(t)}catch(e){} return {status:r.status, j}; }
const out=[];
const first=await get('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100');
const ts = first.j && first.j.data && first.j.data.length ? first.j.data[first.j.data.length-1].ts : null;
out.push({label:'first', status:first.status, n:(first.j&&first.j.data||[]).length, code:first.j&&first.j.code, msg:first.j&&first.j.msg, oldestTs:ts});
await sleep(400);
for(const variant of [
  {label:'after-as-ts-string', p:'/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100&after='+ts},
  {label:'after-now', p:'/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100&after='+Date.now()},
  {label:'no-state', p:'/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&limit=100'},
  {label:'unfilled', p:'/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=unfilled&limit=100'},
  {label:'after-1h-ago', p:'/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100&after='+(Date.now()-3600000)},
  {label:'after-24h-ago', p:'/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100&after='+(Date.now()-86400000)},
]){
  try{ const r=await get(variant.p); const d=(r.j&&r.j.data)||[]; out.push({label:variant.label,status:r.status,n:d.length,code:r.j&&r.j.code,msg:r.j&&r.j.msg, details:d.reduce((a,x)=>a+((x.details||[]).length),0), minTs: d.length?Math.min(...d.map(x=>Number(x.ts))):null}); }
  catch(e){ out.push({label:variant.label, err:String(e)}); }
  await sleep(400);
}
console.log(JSON.stringify(out,null,1));