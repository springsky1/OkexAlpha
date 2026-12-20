const fs=require('fs');const R='reports/liquidation-lab/';
const pg=JSON.parse(fs.readFileSync(R+'param-design-grid.json','utf8'));
const g=pg.coins['BTC-USDT-SWAP'];
console.log('byConfig type',Array.isArray(g.byConfig)?'array':typeof g.byConfig);
const arr=Array.isArray(g.byConfig)?g.byConfig:Object.values(g.byConfig);
console.log('ids',arr.map(x=>x.id));
console.log(JSON.stringify(arr.find(x=>x.id==='G-A'),null,1).slice(0,2000));
console.log('ETH ids', (Array.isArray(pg.coins['ETH-USDT-SWAP'].byConfig)?pg.coins['ETH-USDT-SWAP'].byConfig:Object.values(pg.coins['ETH-USDT-SWAP'].byConfig)).map(x=>x.id));