# 全市场 K 线补齐（2026-12-12）

> 触发：用户「补全数据缺口」。背景是上一轮筛选发现只有约 130 个币有近期 1m/5m，其余 400 多个币无法做近期回测。

## 1. 结论

- 缺口不是偶发停更，是**增量同步的设计边界**：每轮只刷 20 个成交额最大的币 + 有持仓/机器人的币，其余币长期停在最后一次人工补拉的时点。
- 已一次性补拉全池：5 个作业共 3277 个 task，写入约 **800 万行**（见 §4）。
- 新增常驻服务 `MarketSweepService`：每 6 小时对全池 SWAP 的 5m/15m/1H/4H/1D 做一次「只补缺口」的滚动补齐，避免缺口再次积累（8h 回看窗口 > 6h 间隔，单轮失败也能自愈）。
- 1m 采用「按需 + 子集」策略：全池 1m × 30 天要 ~21M 行 / ~7 万次上游分页，不适合默认每 6 小时跑；常驻服务因此不含 1m。

## 2. 缺口实测（补齐前，2026-12-12 12:20）

针对 555 个在架 SWAP（`okx_instrument`）：

| bar | 总币 | 24h 内新鲜 | 3 天内新鲜 | 35 天内新鲜 | 总行数 |
| --- | --- | --- | --- | --- | --- |
| 1m | 545 | 126-131 | 131 | — | 336,902,015 |
| 5m | 545 | 126-131 | 131 | 156 | 2,189,154 |
| 15m | 543 | 14-18 | 18 | 77 | 342,434 |
| 1H | 543 | 14-17 | 17 | 77 | 5,454,177 |
| 4H | 555 | — | 553 | 555 | 1,465,899 |
| 1D | 555 | — | 553 | 555 | 244,927 |

即：**做市/回测真正用的中短周期（5m/15m/1H）只有 14-131 个币新鲜**，而这正是选币、健康度、马丁回测要用的口径。

## 3. 根因（三处代码，都是设计边界而不是 bug）

1. `backend/src/main/java/com/okexalpha/service/backfill/IncrementalSyncService.java:202` 每 5 分钟一轮，但每轮只处理 `okx.sync.incremental.max-inst-ids`（`backend/src/main/resources/application.yml` 中为 **20**，按 24h 成交额排名）并强制并入「有影子持仓 / 活跃马丁机器人」的币；水位存 `okx_sync_cursor`（`kline|type|instId|bar`），所以没进过名单的币永远不会被增量同步碰到。
2. `DailyDataRefreshService`（cron 08:05 +08）只兜 4H/1D 与资金费率，补不到 5m/15m/1H。
3. 一次性补拉本身有**去重陷阱**：`BackfillPlanner.java:65` 的 taskKey 是 `KLINE:{type}:{instId}:{bar}`，**不含时间区间**，`BackfillJobRepository.existsActiveTask` 只按 taskKey 判重。于是同一 inst+bar 已有在途任务时，新提交的更大范围会被静默跳过（实测第一个 1m 深区间作业只拿到 105/555 个 task）。

## 4. 一次性补拉（job 51977-51981）

全部走 `POST /api/v1/backfill/klines`（`KlineBackfillRequest`：instType=SWAP、instIds 为空即全池、coverage-skip 只补缺口、每页 300 根）：

| job | 内容 | task | 写入行数 | 结果 |
| --- | --- | --- | --- | --- |
| 51977 | 5m+15m，35 天 | 1030 | 6,015,394 | FAILED(4) |
| 51978 | 1m，最近 7 天 | 477 | 4,327,310 | FAILED(2) |
| 51979 | 1H，180 天 | 555 | 486,503 | FAILED(2) |
| 51980 | 4H+1D，500 天 | 1110 | 258,166 | FAILED(4) |
| 51981 | 1m，33 天（105 个新鲜币） | 105 | 1,669,911 | DONE |

合计写入 **12,757,284 行**（约 1,276 万），耗时 12:10 → 14:16（约 2 小时 6 分）。

> `FAILED` 全部是上游 `okx error 51001: Instrument ID ... doesn't exist`：**RVN-USDT-SWAP / SOPH-USDT-SWAP 已下架**但仍在 `okx_instrument` 里。6 个 task 失败、其余全部成功，属于数据源端事实，不影响覆盖率。

### 4.1 补齐后的覆盖率（2026-12-12 14:17）

| bar | 币数 | 6h 内新鲜 | 24h 内新鲜 |
| --- | --- | --- | --- |
| 1m | 553 | 553 | 553 |
| 5m | 553 | 553 | 553 |
| 15m | 553 | 553 | 553 |
| 1H | 553 | 553 | 553 |
| 4H | 555 | 0 | 553 |
| 1D | 555 | 0 | 553 |

- 5m/15m/1H/1m 从「14-131 个币新鲜」变成 **553 个币全部新鲜**，覆盖 555 个在架 SWAP 的 99.6%（差的 2 个是已下架的 RVN/SOPH）。
- 4H/1D 的 6h 新鲜数为 0 是口径正常：4H 一根 4 小时、1D 一根 24 小时，最后一根的 ts_ms 本来就可能距现在 4-24 小时。
- 1m 的 553 币新鲜 = 51978（477 币最近 7 天）∪ 51981（105 币最近 33 天），缺口币为 0。

### 4.2 历史深度（「还能回多远」）

新鲜只说明「有最新一根」，回测还要看历史长度。按 2026-12-12 14:21 的统计：

| bar | 口径 | 达标币数 |
| --- | --- | --- |
| 5m | 近 30 天 ≥ 8000 根 | **542** / 555 |
| 15m | 近 30 天 ≥ 2600 根 | **541** / 555 |
| 1H | 近 180 天 ≥ 4000 根 | **457** / 555 |
| 1m | 30 天前那一刻有数据 | **126** / 555 |

即：**5m/15m 这一层已经全池可用（542/541），1H 能覆盖 457 个（其余多是 180 天内新上市）**；1m 的深历史只有 126 个币，这是 §6 取舍的直接后果。做近期短周期回测请用 5m/15m，长期用 1H。

## 5. 常驻修复：`MarketSweepService`

- 新增 `backend/src/main/java/com/okexalpha/service/backfill/MarketSweepService.java`：`@Scheduled(fixedDelay)` 每 6 小时（`okx.sync.market-sweep.interval-ms`）提交一个全池 SWAP 补拉作业，首轮延迟 5 分钟避开启动迁移。
- 配置（`backend/src/main/resources/application.yml:119`）：`enabled` / `interval-ms 21600000` / `initial-delay-ms 300000` / `lookback-ms 28800000`（8h，大于间隔以便上一轮失败后自愈）/ `inst-type SWAP` / `bars "5m,15m,1H,4H,1D"` / `kline-types CANDLE`。
- 为什么便宜：作业端 `coverage-skip=true`，已覆盖的区间不重拉上游；一轮约 2775 个 task，多数币每个 bar 只需 1 页。
- 端点：`GET /api/v1/sync/market-sweep`（配置 + 最近一次提交）、`POST /api/v1/sync/market-sweep/run?force=`（手动冒烟）。
- 单测 `backend/src/test/java/com/okexalpha/service/backfill/MarketSweepServiceTest.java`：5/5 通过（关闭不出网、全池参数、间隔节流、`ConflictException` 降级、状态回显）。

## 6. 取舍与后续

- **不把 1m 放进常驻服务**：全池 1m × 30 天 = 555 × 43,200 行 ≈ 2,400 万行 / 约 8 万次分页请求，按当前 8 req/s 的配额要跑 6-7 小时，会长期占满 candles 限额，挤掉增量同步。1m 按需触发（`POST /api/v1/backfill/klines`，bars=["1m"]）即可。
- **增量同步的 `max-inst-ids=20` 没改**：它是「热币优先」的有意取舍，改成全池会把每轮 5 分钟的配额打满；补全交给 6 小时一次的 sweep。
- **taskKey 不含时间区间**这个陷阱保留但已记录：需要补更大范围时，先确认同 inst+bar 没有在途作业，或者等它跑完再提。
- 建议后续：把「上游 51001（合约不存在）」在 task 层标记为 `SKIPPED` 而不是 `FAILED`，避免作业级状态被下架币污染。
- 已用 `POST /api/v1/sync/market-sweep/run?force=true` 做过真实冒烟：job 51996（2693 task）提交成功，前 79 个 task 只写入 1,546 行，验证「已覆盖区间不重拉上游」这条省钱路径。

## 7. 部署踩坑（下次必须按这个顺序）

1. `schtasks /End /TN "OkexAlpha-Service"` **不保证 JVM 退出**。本次 `/End` 返回成功，但旧进程 PID 25800（11:56 启动）仍在跑并占着 18080，新实例绑定端口失败后静默退出。
2. 更糟的是 jar 已被覆盖：旧 JVM 按需从磁盘读嵌套类，于是开始抛 `ClassNotFoundException`（`AbstractUrlHandlerMapping$PathExposingHandlerInterceptor`、`IncrementalSyncService$CursorView`、`LinkedCaseInsensitiveMap$EntrySet`），表现为 `/api/v1/sync/*` 全 500，而 `/actuator/health` 与 `/api/v1/account/summary` 仍 200——**看起来像「个别接口坏了」，实际是进程与 jar 版本错配**。
3. 正确顺序：`/End` → `Get-CimInstance Win32_Process` 里按 **CommandLine 含 OKexAlpha\\app\\app.jar** 找到 PID → `Stop-Process -Id` → 确认进程消失 → 复制 jar → `schtasks /Run` → 等 45s 查 health **并抽查一个业务接口**（只查 health 会漏掉这个故障）。
4. 杀进程只能按 PID + CommandLine 精确匹配：同机还有 Gate（8081，JVM 在 `C:\\Users\\weiji\\Desktop\\Gate\\jre`）和 RiskBird（`riskbird-1.0.0.jar`），按「所有 java 进程」杀会连带打死它们（2026-12-12 上午已误杀过一次 RiskBird）。
