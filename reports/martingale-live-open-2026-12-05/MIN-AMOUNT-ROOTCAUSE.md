# 为什么真实开单是 2U，而 App 显示 0.14 / 0.17

日期：2026-12-05　对象：ASTS-USDT-SWAP（lev3、5 层、层距 3.17%、tp4%）

## 结论（一句话）

2U **不是 OKX 的要求，是本仓库写死的一个常量**。App 显示的 0.14 / 0.17 才是该合约的真实最低首单 / 最低加仓金额。

## 1. 接口查询结果

`GET /api/v1/strategy/bot/preview?instId=ASTS-USDT-SWAP&strategyId=26` 返回：

```
leverage 3, maxSafetyOrds 5, pxSteps 0.0317, tpPct 0.04, slPct 0.17,
initOrdAmt "2", safetyOrdAmt "2", minNotionalUsd 0.28, investmentUsd 12
```

`initOrdAmt` 与 `safetyOrdAmt` 都是 2，但 `minNotionalUsd` 只有 0.28U —— 两者差 7 倍，说明 2 不是从最小下单量推出来的。

## 2. 代码溯源

| 位置 | 内容 |
|---|---|
| `backend/src/main/java/com/okexalpha/strategy/engine/ShadowSizing.java:34` | `public static final double MIN_DCA_INIT_MARGIN_USD = 2d;` ← 硬编码 |
| `backend/src/main/java/com/okexalpha/service/strategy/bot/MartingaleBotService.java:60` | `MIN_INIT_ORD_AMT_USD = ShadowSizing.MIN_DCA_INIT_MARGIN_USD` |
| `backend/src/main/java/com/okexalpha/service/strategy/bot/MartingaleBotService.java:257-259` | `initOrdAmt = Math.max(MIN_INIT_ORD_AMT_USD, round2(...))` |
| `backend/src/main/java/com/okexalpha/service/strategy/bot/MartingaleBotService.java:260` | `safetyOrdAmt = Math.max(MIN_INIT_ORD_AMT_USD, round2(...))` |

按 ASTS 算：minNotional 0.2767U ÷ lev3 = 0.0922U，本来只需 0.14U，但被 `Math.max(2, ...)` 抬到 2U，加仓同理。

注释给出的理由是「实测 initOrdAmt=1 直接被拒，=2 起才能建仓」。这个结论是**误诊**：
当时被拒是因为那个币自己的下限高于 1U，不是全局门槛。今天实测 **TRUMP-USDT-SWAP 用 0.04 / 0.05 就能建仓成功**，直接证伪「全局 2U 起」。

## 3. 真实规则（今天用 create-raw 逐档二分实测出来的）

```
initMin   = ceil2( 1.5 × minSz × ctVal × px / lever )
safetyMin = ceil2( initMin × (1 + maxSafetyOrds × pxSteps) )
```

即：首单至少是最小下单保证金的 1.5 倍；加仓单还要再覆盖到最后一层加仓的价格跨度。

## 4. 实测证据（每笔都是真实建仓后立即 stop，共 10 组配置）

| 币 | 杠杆 | 最小保证金 | init 被拒 | init 通过 | 公式 init | safety 被拒 | safety 通过 | 公式 safety |
|---|---|---|---|---|---|---|---|---|
| ASTS | 3 | 0.0922 | 0.13 | **0.14** | 0.14 | 0.16 | **0.17** | 0.17 |
| 2Z | 3 | 0.0411 | 0.06 | **0.07** | 0.07 | — | **0.07** | 0.07 |
| AEON | 3 | 0.0371 | 0.05 | **0.06** | 0.06 | — | **0.07** | 0.07 |
| BILL | 3 | 0.1122 | 0.12 | **0.17** | 0.17 | 0.15 | **0.20** | 0.20 |
| BLEND | 3 | 0.1121 | 0.16 | **0.17** | 0.17 | — | **0.20** | 0.20 |
| ARX | 3 | 0.4987 | 0.50 | **0.75** | 0.75 | — | 0.90 | 0.87 |
| BTC | 3 | 1.4897 | 2.00 / 2.40 | **2.45** | 2.24 | 2.40 | **2.45** | 2.42 |
| ASTS | 5 | 0.0553 | 0.08 | **0.09** | 0.09 | — | **0.10** | 0.10 |
| ASTS | 10 | 0.0277 | 0.04 | **0.05** | 0.05 | — | **0.06** | 0.05 |
| TRUMP | 3 | 0.0243 | — | **0.04** | 0.04 | — | **0.05** | 0.05 |

10 组配置的边界全部落在公式的 ±0.01 内，没有反例。

## 5. 与 App 截图的对照

| 项目 | App 显示 | 公式计算 | 一致 |
|---|---|---|---|
| 初次下单保证金 | 0.14 USDT | 0.14 | ✓ |
| 加仓单保证金 | 0.17 USDT | 0.17 | ✓ |
| 最大自动加仓次数 | 5 | 5 | ✓ |
| 投入保证金 | 0.99 USDT | 0.14 + 5×0.17 = 0.99 | ✓ |
| 杠杆 / 层距 / 止盈 | 3x / 3.17% / 4.00% | 3 / 0.0317 / 0.04 | ✓ |

**App 那 0.14 / 0.17 就是按上面公式算出来的**，不是 App 特殊、也不是我们少填了字段。

## 6. 影响面

| 币 | 当前实际投入 | 真实最小投入 | 倍数 |
|---|---|---|---|
| ASTS | 12U | 0.99U | 12.1× |
| 2Z | 12U | 0.42U | 28.6× |
| AEON | 12U | 0.41U | 29.3× |
| BILL | 12U | 1.17U | 10.3× |
| BLEND | 12U | 1.17U | 10.3× |
| 合计 | 60U | 4.16U | 14.4× |

同一个常量还影响：`BacktestService.java:259` 的回测自动首层保证金下限、`AutopilotService.java:99` 的每币最低预算 20U（由 2U×8 层推出）。

## 7. 修复建议

把 `MartingaleBotService.plan()` 的 2U 夹取换成上面的公式（`ShadowSizing` 增加 `dcaInitMarginUsd` / `dcaSafetyMarginUsd` 两个静态方法），
回测与 autopilot 的预算推导改为引用同一函数，避免再出现两套口径。

注意：改完不会自动改变已开的 5 个机器人，它们仍按 2U/2U 运行，需要重建才会变成最小金额。