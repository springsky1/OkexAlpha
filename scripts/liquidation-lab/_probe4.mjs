const BASE='https://www.okx.com';
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function get(p){ const r=await fetch(BASE+p,{headers:{accept:'application/json'}}); const t=await r.text(); let j=null; try{j=JSON.parse(t)}catch(e){} return {status:r.status, j}; }
const out={};
const first=await get('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100');
const rec=first.j.data[0];
out.topLevelKeys=Object.keys(rec);
out.tsField=JSON.stringify(rec.ts);
out.instId=rec.instId; out.instFamily=rec.instFamily; out.uly=rec.uly;
out.nDetails=(rec.details||[]).length;
out.detailSample=(rec.details||[]).slice(0,2);
const dts=(rec.details||[]).map(d=>Number(d.ts));
out.detailTsMin=Math.min(...dts); out.detailTsMax=Math.max(...dts);
out.spanMinOfThisPage=+(((Math.max(...dts)-Math.min(...dts))/60000).toFixed(2));
out.nowMinusNewestMin=+(((Date.now()-Math.max(...dts))/60000).toFixed(2));
out.nowMinusOldestMin=+(((Date.now()-Math.min(...dts))/60000).toFixed(2));
await sleep(400);
// page using details ts
const probe=[];
for(const label of ['after-minDetailTs','after-minDetailTs-minus1','after-now']){
  let url='/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100&after=';
  if(label==='after-minDetailTs') url+=Math.min(...dts);
  if(label==='after-minDetailTs-minus1') url+=Math.min(...dts)-1;
  if(label==='after-now') url+=Date.now();
  const r=await get(url); const d=(r.j&&r.j.data)||[];
  probe.push({label,status:r.status,n:d.length,code:r.j&&r.j.code,msg:r.j&&r.j.msg,
    details:d.reduce((a,x)=>a+((x.details||[]).length),0),
    min: d.length?Math.min(...d.flatMap(x=>(x.details||[]).map(y=>Number(y.ts)))):null,
    max: d.length?Math.max(...d.flatMap(x=>(x.details||[]).map(y=>Number(y.ts)))):null});
  await sleep(400);
}
out.probe=probe;
console.log(JSON.stringify(out,null,1));