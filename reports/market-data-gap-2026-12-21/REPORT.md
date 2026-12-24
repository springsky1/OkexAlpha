# 全市场 K 线缺口巡检与修复（2026-12-21）

> 触发：用户「检查近 2 个月 K 线是否存在缺口」。本轮完成：缺口实测 → 根因修复（按周期覆盖刷新 + sweep 按周期回看 + 窗口化巡检接口 + 定时缺口巡检）→ 三阶段回补 → 回补后验证。

## 1. 结论

- **存在缺口，且是系统性积累**：12-20 17:00 → 12-21 04:30 全池断档约 11.5 小时（5m 428 段/415 币/89,054 根；15m 533/533/21,229；1H 534/534/4,983；4H 4/2/58；1D 4/2/10）；12-14 → 12-19 的 5m 15 币；11-04/11-06 的 1m 老洞 13+10 币；RESOLV 1m 12-12→12-19。
- **根因是配置口径不匹配**：`coverage-refresh-ms` 固定 24h，而 sweep 间隔 6h、回看 8h，中间 16 小时的空档里缺口不会被识别；`market-sweep` 所有周期共用 8h 回看，停更超过 8h 的币永远补不回；1m 不在 sweep 周期列表里。
- **已修复并回补**：6 个回补作业（64078-64083）全部 DONE，写入 **1,742,779 行**，失败 0；62 天窗口内 CANDLE 仅剩 3 个已下架币（PNUT/RVN/SOPH）的不可补缺口，MARK 全部为 0；24h 定时巡检 `combosWithGaps=0`。

## 2. 缺口实测（回补前，2026-12-21 22:00–22:15）

口径：`okx_kline` 中 `okx_instrument` state='live' 的 555 个 SWAP，窗口 62 天（1488h），缺口 = 相邻 `ts_ms` 差 > 周期；1m 当时按 168h 扫。

| bar | 类型 | 缺口段 | 币数 | 缺失根数 | 最大缺口 |
| --- | --- | --- | --- | --- | --- |
| 1m (168h) | CANDLE | 389 | 389 | 256,645 | CVNA/CXMT/CYPH 各 662 |
| 5m | CANDLE | 428 | 415 | 89,054 | RIVER 6,072；MMT 1,743；WLD 1,728 |
| 15m | CANDLE | 533 | 533 | 21,229 | PNUT 83；NOT/NVDL 44 |
| 1H | CANDLE | 534 | 534 | 4,983 | RVN/SOPH 99；ETHFI 11 |
| 4H | CANDLE | 4 | 2 | 58 | RVN/SOPH |
| 1D | CANDLE | 4 | 2 | 10 | RVN/SOPH |

## 3. 根因与修复

| 问题 | 修复 | 文件 |
| --- | --- | --- |
| `coverage-refresh-ms` 固定 24h，新缺口要等 24h 才被覆盖检查识别 | 新增 `okx.backfill.coverage-refresh-ms-by-bar`（1m:3m、5m:15m、15m:45m、1H:3h、4H:12h、1D:3d，即 3×周期），`OkxProperties.Backfill.coverageRefreshMsFor(bar)` 优先取 map，缺省回退旧值 | `backend/src/main/java/com/okexalpha/config/OkxProperties.java`、`backend/src/main/resources/application.yml` |
| `KlineTaskHandler` 固定用 `coverageRefreshMs` | 改为 `coverageRefreshMsFor(bar.code())` | `backend/src/main/java/com/okexalpha/service/backfill/KlineTaskHandler.java` |
| `MarketSweepService` 所有周期共用 8h 回看，停更超过 8h 的币补不回 | 新增 `lookback-ms-by-bar`（1m:7d，5m/15m/1H/4H/1D:14d），`lookbackFor(bar)` 按周期取，缺省回退 `lookbackMs`；`Status` 增加 `lookbackMsByBar` | `backend/src/main/java/com/okexalpha/service/backfill/MarketSweepService.java`、`application.yml` |
| 缺少按窗口查缺口的能力（原 `DataQualityService` 只扫近 7 天） | `KlineRepository` 新增 `gapsInWindow` / `latestTsInWindow`（LAG + 字面量等值 + 字面量 ts 范围，走压缩 chunk 剪枝）；新增 `GET /api/v1/data/gaps?bar=&klineType=&hours=&limit=` 与 `GET /api/v1/data/gaps/status` | `backend/src/main/java/com/okexalpha/repository/KlineRepository.java`、`backend/src/main/java/com/okexalpha/web/DataQualityController.java` |
| 没有常态巡检 | 新增 `KlineGapMonitorService`：`@Scheduled` 默认每 30 分钟扫近 24h 的 1m/5m/15m/1H/4H/1D × CANDLE/MARK，有缺口记 warn，结果保留在 `/data/gaps/status` | `backend/src/main/java/com/okexalpha/service/backfill/KlineGapMonitorService.java`、`application.yml`（`okx.sync.gap-monitor`） |

测试：`OkxPropertiesBindingTest`、`KlineCoverageTest`（按周期刷新只补长窗口尾部）、`MarketSweepServiceTest`（按周期回看、解析逗号串）、新增 `KlineGapMonitorServiceTest`；`BackfillPlannerTest`/`BackfillRunnerTest`/`KlinePaginationTest` 同步构造器签名。

## 4. 回补执行（job 64078-64083）

提交方式：`POST /api/v1/backfill/klines`，全池 SWAP（`instIds` 为空），窗口 62 天，coverage-skip 只补缺口，每页 300 根。部署新 jar 后 22:16:40 重启服务（PID 17860）。sweep 在 22:28:25 自动提交的 12 个重复作业（64084-64095）已全部取消，避免重复占配额。

| job | bar | task | done | skip | fail | 写入行数 | 开始(+08) | 结束(+08) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 64078 | 1m | 1110 | 1104 | 6 | 0 | 956,998 | 22:18:18 | 23:24:19 |
| 64079 | 5m | 1110 | 1104 | 6 | 0 | 640,600 | 22:18:18 | 23:19:35 |
| 64080 | 15m | 1110 | 1104 | 6 | 0 | 124,377 | 22:18:19 | 23:17:33 |
| 64081 | 1H | 1110 | 1104 | 6 | 0 | 12,586 | 22:18:19 | 23:10:42 |
| 64082 | 4H | 1110 | 1104 | 6 | 0 | 4,906 | 22:18:19 | 23:04:55 |
| 64083 | 1D | 1110 | 1104 | 6 | 0 | 3,312 | 22:18:20 | 22:58:38 |
| 合计 | — | 6660 | 6624 | 36 | 0 | **1,742,779** | — | 约 66 分钟 |

SKIPPED 全部是 `okx error 51001: Instrument ID doesn't exist`：**PNUT-USDT-SWAP / RVN-USDT-SWAP / SOPH-USDT-SWAP** 三个币在 OKX 已下架，但 `okx_instrument` 仍保留 state='live'（updated_at 11-14/11-29 旧数据），每个周期 × CANDLE/MARK 各 1 个 task 被跳过。

## 5. 回补后验证（2026-12-21 23:27–23:31）

### 5.1 定时巡检（24h 窗口，23:01:02 扫描）

`GET /api/v1/data/gaps/status` → `combosWithGaps=0`（12 个组合全部无缺口）。

### 5.2 62 天窗口（`GET /api/v1/data/gaps?bar=X&klineType=T&hours=1488`）

| bar | CANDLE 缺口段/币/根 | MARK 缺口段/币/根 | 剩余缺口明细 |
| --- | --- | --- | --- |
| 1m | 4 / 3 / 47,740 | 0 / 0 / 0 | PNUT 41,560 + 2,060；RVN 2,060；SOPH 2,060 |
| 5m | 1 / 1 / 248 | 0 / 0 / 0 | PNUT 248 |
| 15m | 1 / 1 / 83 | 0 / 0 / 0 | PNUT 83 |
| 1H | 2 / 2 / 198 | 0 / 0 / 0 | RVN 99；SOPH 99 |
| 4H | 4 / 2 / 58 | 0 / 0 / 0 | RVN 24+5；SOPH 24+5 |
| 1D | 4 / 2 / 10 | 0 / 0 / 0 | RVN 4+1；SOPH 4+1 |

- **剩余缺口全部集中在已下架的 3 个币**，上游已无该合约数据（51001），无法回补；其余 552 个在架 SWAP 在 62 天窗口内 CANDLE 与 MARK 均无缺口。
- 接口耗时：1m 62 天约 100s/类型（LAG 扫 ~5000 万行），5m 约 23s，其余周期 <15s。

### 5.3 测试

`scripts/mvn.cmd test`：Tests run: 1141, Failures: 0, Errors: 0, Skipped: 2，BUILD SUCCESS（新增/修改的 OkxPropertiesBindingTest 3、KlineCoverageTest 28、MarketSweepServiceTest 9、KlineGapMonitorServiceTest 2 均通过）。

## 6. 遗留与建议

1. **下架币残留**：PNUT/RVN/SOPH 仍在 `okx_instrument` 中标记 live，导致缺口巡检永远报这 3 个币；建议后续把 `okx_instrument` 同步改为实时拉取并标记下架（本轮未改，属独立问题）。
2. **1m 巡检耗时**：62 天 1m 窗口扫描约 100s/类型，接口有 60s 超时风险；日常用 24h 定时巡检（默认 30 分钟一轮）足够，历史大窗口建议后台跑或只用 1m/5m 短窗口。
3. 1m sweep 回看 7 天、其余 14 天；若出现超过 14 天的长期停更，需要手工提交回补作业（coverage-skip 会按新配置的 3×周期刷新阈值识别缺口）。
