const fs=require('fs');
const R='reports/liquidation-lab/';
const g=JSON.parse(fs.readFileSync(R+'grid-decompose.json','utf8'));
for(const c of ['BTC','ETH']){const r=g.coins[c];
console.log('##',c,'starts',r.starts,'lastPx',r.lastPx);
for(const b of r.baseline){if(b.note)continue;console.log(' base',b.horizon,'n',b.n,'mean',b.mean,'ci',b.ci,b.sig,'tp',b.tpProfit,'tc',b.tpCount,'exit',b.exitPnl,'fee',b.fee,'loss',b.lossProb,'stop',b.stopRate,'layer',b.layer,'rounds',b.rounds,'stuck',b.stuckRate,'worst',b.min,'med',b.median,'p05',b.p05);}
}
const p=JSON.parse(fs.readFileSync(R+'param-design-grid.json','utf8'));
console.log('\n## options keys',Object.keys(p));
console.log(JSON.stringify(p).slice(0,1500));