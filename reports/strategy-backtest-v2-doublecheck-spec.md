# Strategy Backtest V2.0 Doublecheck Spec

## Goal

在 OkexAlpha 中提供可提交、可回放、可对账的 OKX 永续合约马丁机器人策略回测 V2.0。

## Scope

范围包括后端 V2 DTO、控制器、编排服务、OKX 马丁阶梯预览、历史回放参数接线与最近 30 天实盘证据对账；前端 V2 工作台、导航、API 契约、生产静态产物；保留工作树中与本功能无关的已有改动。

## Acceptance criteria

- V2 presets、preview、runs、detail、reconciliation 端点存在且前后端路径一致。
- 工作台 side、首档 marginUsd、safetyOrderCount、pxStepsPct、volumeMultiplier、pxStepsMult 进入真实 BacktestRequest/EngineConfig。
- 首单独立计数，BOT_LADDER 的 pxStepsMult=1 与几何层距有可验证回放差异。
- 对账摘要包含 run/account/bots/reconciliation/marketEvidence，按最近 30 天和 instId 收窄并显式给出 coverage/gaps。
- 后端全量测试通过，前端类型检查、V2/既有回测定向测试和生产构建通过，构建产物部署到 backend/src/main/resources/static。

## Failure modes

- 非法方向、价格、数量、倍率和安全单数量必须拒绝。
- pxStepsMult=1 标记等距校准，其他正值标记情景未校准并改变 BOT_LADDER 触发。
- firstEntryPrice 只用于阶梯预览，历史回放使用 K 线入场价。
- 对账无法覆盖的委托或缺失 algoId 必须进入 gaps/coverage，不能伪造匹配。
- 运行中的外部旧 app.jar 未重启时不得声称 18080 已部署 V2。

## Priorities

优先保证 OKX 合约马丁语义、参数真实接线、实盘证据可追溯和现有功能兼容；页面效果和额外寻优能力次于回放正确性；不因无关前端既有失败扩大本次范围。

## Non-goals

- 不替换或重启用户正在运行的 C:\Users\weiji\Desktop\OKexAlpha\app\app.jar。
- 不下真实订单、不修改账户配置或密钥。
- 不修复与 V2 无关的导航、Pinia 或硬编码颜色测试失败。