package com.okexalpha.service.strategy.shadow;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.okexalpha.client.OkxApiClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.repository.ShadowRepository.ShadowStrategyRow;
import com.okexalpha.strategy.engine.ParamFingerprint;
import com.okexalpha.strategy.engine.ShadowMath;
import com.okexalpha.strategy.engine.ShadowSizing;
import com.okexalpha.strategy.engine.StrategyParams;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 影子引擎（阶段 C / P2）：把已被提升为 CANDIDATE/PROMOTED 的策略放进本地账本跑起来，<b>不发任何真实订单</b>。
 *
 * <p>每轮（默认 5s）：拉一次 SWAP 行情 → 对每个影子策略的 universe 逐币判断开仓/加仓/止盈/止损/强平/超时 →
 * 写 okx_shadow_order + okx_shadow_position → 最后写一条 okx_portfolio_snapshot。</p>
 *
 * <p>另支持「手工复制开仓」（{@link #openManual}）：把一笔真实订单按当前价写进影子账本，strategy_id 为空；
 * 这类持仓在 tick 末尾用 Trading 默认参数复用同一套管理逻辑（止盈/止损/强平/超时/加仓），同样占用
 * {@code max-shadow-positions} 名额。</p>
 *
 * <p>开仓金额口径（R5）：默认取平台允许的<b>最小下单量</b>（okx_min_order.min_sz 张，名义 ≈ minNotionalUsd），
 * 这样每天可以开一批单笔最小仓，避免单个大持仓造成大幅亏损；只有显式给 okx_strategy.capital_per_coin_usd
 * 或 okx.strategy.trading.capital-per-coin-usd 时才按该金额放大。{@code okx.strategy.trading.min-lot-sizing=true}
 * 则强制只开最小张数（等价于把每笔保证金压到「1 张名义 ÷ 杠杆」），与真实单的 minSz 口径对齐。</p>
 *
 * <p><b>与真实账户解耦</b>：影子账本只用于策略跟踪与复盘，<b>不再</b>受真实账户余额/已用保证金约束
 * （原来的共享账户闸门会让影子仓位被几百 U 的真实权益挡住，回测与影子对不上）。影子侧只保留策略自身的
 * {@code accountCapitalUsd} 权益闸门（{@link ShadowMath#allowsLayer}），与 {@code MartingaleBacktester}
 * 同一条判据；影子自己的开仓名额由 {@code okx.strategy.trading.max-shadow-positions} 单独控制。</p>
 */
@Service
public class ShadowEngine {

    private static final Logger log = LoggerFactory.getLogger(ShadowEngine.class);

    private static final String REASON_OPEN = "OPEN";
    private static final String REASON_LAYER = "LAYER";
    /** 手工复制开仓写入的影子订单原因（strategy_id 为空，不与策略开仓混在一起）。 */
    private static final String REASON_COPY_OPEN = "COPY_OPEN";

    /** OKX 合约杠杆上限（手工开仓的校验边界）。 */
    public static final int LEVERAGE_MAX = 125;
    /** 手工开仓的缺省杠杆（与策略参数缺省值一致）。 */
    public static final int DEFAULT_LEVERAGE = 5;

    private final ShadowRepository repository;
    private final OkxApiClient client;
    private final OkxProperties properties;
    private final ObjectMapper objectMapper;
    private final ShadowLedgerService ledger;
    private int skippedInsufficientCash;
    private int skippedCooldown;

    /** 已就「张数与名义不一致」告警过的持仓 id：历史脏行每 5 秒打一条会淹掉整个日志，只留首次。 */
    private final Set<Long> inconsistentWarned = ConcurrentHashMap.newKeySet();

    private final AtomicBoolean running = new AtomicBoolean();
    private volatile long lastTickAtMs;
    private volatile long lastTickDurationMs;
    private volatile String lastNote = "尚未运行";
    private volatile Map<String, Double> lastPrices = Map.of();

    @Autowired
    public ShadowEngine(ShadowRepository repository, OkxApiClient client, OkxProperties properties,
            ObjectMapper objectMapper, ShadowLedgerService ledger) {
        this.repository = repository;
        this.client = client;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.ledger = ledger;
    }

    public ShadowEngine(ShadowRepository repository, OkxApiClient client, OkxProperties properties,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.client = client;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.ledger = new ShadowLedgerService(repository);
    }

    /** 调度入口：固定间隔触发（默认 5s），上一轮没跑完就跳过本轮。 */
    @Scheduled(fixedDelayString = "${okx.strategy.shadow.tick-interval-ms:5000}", initialDelayString = "20000")
    public void scheduledTick() {
        tick();
    }

    public long lastTickAtMs() {
        return lastTickAtMs;
    }

    public long lastTickDurationMs() {
        return lastTickDurationMs;
    }

    public String lastNote() {
        return lastNote;
    }

    public Double lastPrice(String instId) {
        return lastPrices.get(instId);
    }

    /** 当前参与影子运行的策略（供健康度检查复用）。 */
    public List<ShadowStrategyRow> activeStrategies() {
        return repository.activeShadowStrategies();
    }

    /** 策略 id → 参数（解析失败的不放进来）。 */
    public Map<Long, StrategyParams> strategyParams() {
        Map<Long, StrategyParams> out = new LinkedHashMap<>();
        for (ShadowStrategyRow strategy : activeStrategies()) {
            try {
                out.put(strategy.id(), paramsOf(strategy));
            } catch (RuntimeException ex) {
                log.warn("策略 {} 参数解析失败：{}", strategy.name(), ex.toString());
            }
        }
        return out;
    }

    /**
     * Trading 默认参数：手工复制开仓（未指定策略时）与手工持仓的管理口径。
     * 层数/步长/止盈止损沿用策略缺省（5 层 / 2.5% / 1.0 / 2% / 25% / 48h），费率与滑点取 okx.strategy.trading。
     */
    public StrategyParams defaultParams() {
        OkxProperties.Strategy.Trading trading = properties.strategy().trading();
        // 手工/默认参数没有归属账户：账户权益按"首仓预算"给，等于不允许自动加仓（fail-closed）
        return new StrategyParams(StrategyParams.LONG, 100d, DEFAULT_LEVERAGE, 5, 2.5d, 1.0d, 2.0d, 25.0d, 48,
                trading.feeTaker(), trading.feeMaker(), 0.01d, trading.slippageBps(), 100d);
    }

    /**
     * 解析参数 JSON（字段缺省值与 paramsOf 完全一致）；手工复制开仓要沿用已有策略参数时复用。
     *
     * <p>字段非法（如 stopLossPct 越界）时由 StrategyParams 的校验抛 IllegalArgumentException，调用方转 400。</p>
     */
    public StrategyParams paramsFromJson(String paramsJson) {
        JsonNode node = paramsJson == null ? null : objectMapper.readTree(paramsJson);
        String side = firstText(node, StrategyParams.LONG, "side");
        if (!StrategyParams.LONG.equals(side) && !StrategyParams.SHORT.equals(side)) {
            side = StrategyParams.LONG;
        }
        double margin = firstNumber(node, 100d, "initialMarginUsd");
        double accountCapital = firstNumber(node, margin, "accountCapitalUsd");
        return new StrategyParams(side, margin,
                (int) Math.round(firstNumber(node, 5d, "leverage")),
                (int) Math.round(firstNumber(node, 5d, "maxLayers")),
                firstNumber(node, 2.5d, "layerStepPct"),
                firstNumber(node, 1.0d, "layerScale"),
                firstNumber(node, 2.0d, "takeProfitPct"),
                firstNumber(node, 25.0d, "stopLossPct"),
                (int) Math.round(firstNumber(node, 48d, "maxHoldHours")),
                firstNumber(node, 0.0005d, "feeTaker"),
                firstNumber(node, 0.0002d, "feeMaker"),
                firstNumber(node, 0.01d, "fundingPer8hPct"),
                firstNumber(node, 2d, "slippageBps"),
                accountCapital);
    }

    /** 一轮 tick 的结果汇总。 */
    public record TickResult(int strategies, int opened, int closed, int layered, int marked, int skipped,
            long durationMs, String note) {
    }

    /** 执行一轮（手动触发与调度共用）。 */
    public TickResult tick() {
        long start = System.currentTimeMillis();
        if (!properties.strategy().enabled()) {
            lastNote = "okx.strategy.enabled=false，跳过影子引擎";
            return new TickResult(0, 0, 0, 0, 0, 0, 0L, lastNote);
        }
        if (!running.compareAndSet(false, true)) {
            lastNote = "上一轮 tick 尚未结束，跳过";
            return new TickResult(0, 0, 0, 0, 0, 0, 0L, lastNote);
        }
        int strategies = 0;
        int opened = 0;
        int closed = 0;
        int layered = 0;
        int marked = 0;
        int skipped = 0;
        skippedInsufficientCash = 0;
        skippedCooldown = 0;
        try {
            List<ShadowStrategyRow> active = repository.activeShadowStrategies();
            strategies = active.size();
            // 手工复制开仓的持仓（strategy_id IS NULL）也要盯盘，所以它们存在时同样拉一次行情
            List<ShadowPositionRow> manual = repository.manualOpenPositions();
            Map<String, Double> prices = active.isEmpty() && manual.isEmpty() ? Map.of() : prices();
            lastPrices = prices;
            int maxPositions = Math.max(1, properties.strategy().trading().maxShadowPositions());
            // 参数指纹去重表：币|方向|指纹。只对「本币本方向已有同参持仓」跳过，避免同一段行情被记多份样本。
            Set<String> openFingerprints = fingerprints();
            int duplicates = 0;
            for (ShadowStrategyRow strategy : active) {
                StrategyParams params;
                try {
                    params = paramsOf(strategy);
                } catch (RuntimeException ex) {
                    log.warn("影子策略 {} 参数不可用，跳过：{}", strategy.name(), ex.toString());
                    skipped++;
                    continue;
                }
                boolean longSide = StrategyParams.LONG.equals(params.side());
                List<String> universe = universeOf(strategy);
                Map<String, ShadowPositionRow> byInst = new HashMap<>();
                for (ShadowPositionRow pos : repository.openPositions(strategy.id())) {
                    byInst.put(pos.instId(), pos);
                }
                // 名额按策略独立计算，不再全局共享：影子账本只做复盘跟踪、不占真实资金，
                // 全局名额会让先跑的策略（universe 547 币）一次吃满 50 笔，后面几个策略一笔都开不出来
                // ——run 14/15 的 shadowOpened=0 就是这么来的，跟踪复盘的价值全丢了。
                int strategyOpen = byInst.size();
                for (String instId : universe) {
                    Double px = prices.get(instId);
                    if (px == null || px <= 0d) {
                        skipped++;
                        continue;
                    }
                    ShadowPositionRow pos = byInst.get(instId);
                    if (pos == null) {
                        if (ledger.reentryBlocked(instId)) {
                            skippedCooldown++;
                            skipped++;
                            continue;
                        }
                        if (strategyOpen >= maxPositions) {
                            skipped++;
                            continue;
                        }
                        if (!fingerprintFree(openFingerprints, params, instId, longSide)) {
                            duplicates++;
                            skipped++;
                            continue;
                        }
                        if (openPosition(strategy, params, instId, px, longSide, openFingerprints)) {
                            opened++;
                            strategyOpen++;
                        } else {
                            skipped++;
                        }
                    } else {
                        Outcome outcome = manage(strategy.id(), params, pos, px, longSide);
                        if (outcome.closed()) {
                            closed++;
                        } else {
                            marked++;
                        }
                        if (outcome.layered()) {
                            layered++;
                        }
                    }
                }
            }
            // 手工持仓：不受策略 universe 限制，统一用 Trading 默认参数管理（同样计入 max-shadow-positions 名额）
            if (!manual.isEmpty()) {
                StrategyParams manualParams = defaultParams();
                for (ShadowPositionRow pos : manual) {
                    Double px = prices.get(pos.instId());
                    if (px == null || px <= 0d) {
                        skipped++;
                        continue;
                    }
                    Outcome outcome = manage(null, manualParams, pos, px, StrategyParams.LONG.equals(pos.side()));
                    if (outcome.closed()) {
                        closed++;
                    } else {
                        marked++;
                    }
                    if (outcome.layered()) {
                        layered++;
                    }
                }
            }
            snapshot(opened > 0 || closed > 0 || layered > 0);
            long duration = System.currentTimeMillis() - start;
            lastNote = "strategies=" + strategies + " opened=" + opened + " closed=" + closed + " layered=" + layered
                    + " marked=" + marked + " skipped=" + skipped
                    + (duplicates > 0 ? " duplicateParams=" + duplicates : "")
                    + (skippedInsufficientCash > 0 ? " skippedInsufficientCash=" + skippedInsufficientCash : "")
                    + (skippedCooldown > 0 ? " skippedCooldown=" + skippedCooldown : "");
            log.debug("shadow tick {}", lastNote);
            return new TickResult(strategies, opened, closed, layered, marked, skipped, duration, lastNote);
        } catch (RuntimeException ex) {
            lastNote = "影子引擎异常：" + ex;
            log.warn("shadow tick failed", ex);
            return new TickResult(strategies, opened, closed, layered, marked, skipped,
                    System.currentTimeMillis() - start, lastNote);
        } finally {
            lastTickAtMs = System.currentTimeMillis();
            lastTickDurationMs = lastTickAtMs - start;
            running.set(false);
        }
    }

    // ---------------------------------------------------------------- 开仓 / 管理

    /** 手工复制开仓的记账入参（instId/side/sz/px 的校验与取价在 QueryService，这里只负责落账）。 */
    public record ManualOpenSpec(String instId, boolean longSide, Double sz, double px, int leverage, Long strategyId,
            StrategyParams params) {
    }

    /** 手工复制开仓的记账结果（positionId/orderId 便于前端回显）。 */
    public record ManualOpenResult(long positionId, long orderId, String instId, String side, double sz,
            boolean usedMinSz, double entryPx, double notionalUsd, double marginUsd, double liqPx) {
    }

    /**
     * 手工复制开仓：把一笔真实订单（instId/side/sz/px/leverage）按当前价写进影子账本，<b>不向交易所发单</b>。
     *
     * <p>sz 为空取平台最小下单量（okx_min_order.min_sz）；最小下单量快照缺失或不可交易时抛 BadRequest，
     * 提示先刷新最小下单量（POST /api/v1/strategy/min-order/refresh）。</p>
     */
    public ManualOpenResult openManual(ManualOpenSpec spec) {
        MinOrderRow minOrder = repository.findMinOrder(spec.instId());
        if (!usable(minOrder)) {
            throw new BadRequestException("no min-order snapshot for " + spec.instId()
                    + "; refresh it first (POST /api/v1/strategy/min-order/refresh)");
        }
        ContractSpec contract = contractOf(minOrder);
        if (!(contract.ctVal() > 0d)) {
            throw new BadRequestException("contract value (ctVal) is unavailable for " + spec.instId()
                    + "; refresh min-order snapshot first (POST /api/v1/strategy/min-order/refresh)");
        }
        double sz = spec.sz() == null ? minOrder.minSz() : spec.sz();
        if (!(sz > 0d) || !Double.isFinite(sz)) {
            throw new BadRequestException("sz must be > 0");
        }
        boolean usedMinSz = spec.sz() == null;
        boolean longSide = spec.longSide();
        double slip = spec.params().slippageBps() / 10000d;
        double entry = longSide ? spec.px() * (1d + slip) : spec.px() * (1d - slip);
        // 名义 = 张数 × ctVal × 成交价（实时口径），不再用快照里的旧 refPx
        double notional = contract.perContractUsd(entry) * sz;
        double margin = notional / spec.leverage();
        double liq = ShadowMath.liqPrice(entry, longSide, spec.leverage());
        String side = longSide ? StrategyParams.LONG : StrategyParams.SHORT;
        long now = System.currentTimeMillis();
        double entryFee = Math.max(0d, spec.params().feeTaker()) * notional;
        String ownerKey = spec.strategyId() == null ? "manual" : "strategy:" + spec.strategyId();
        ShadowLedgerService.OpenResult opened;
        try {
            opened = ledger.open(new ShadowLedgerService.OpenCommand(spec.strategyId(), spec.instId(), side,
                    longSide ? "buy" : "sell", sz, entry, spec.px(), notional, spec.leverage(), liq, margin,
                    entryFee, null, ownerKey, REASON_COPY_OPEN, "OPEN", null));
        } catch (ShadowLedgerService.InsufficientCashException ex) {
            throw new BadRequestException(ex.getMessage());
        }
        ledger.recordSnapshot(true);
        return new ManualOpenResult(opened.positionId(), opened.orderId(), spec.instId(), side, sz, usedMinSz, entry, notional, margin,
                liq);
    }

    /**
     * 强制平仓<b>单笔</b>影子持仓（健康度检查的 AUTO_EXIT 通道）：按当前标记价结算，含手续费与资金费，只动本地账本。
     *
     * <p>调用方必须逐笔指明目标持仓：早期实现让健康度检查遍历全部持仓无差别全平，任何一次误报都会清空整个账本。</p>
     *
     * @return 是否真的平掉了该笔持仓
     */
    public boolean forceClose(ShadowPositionRow pos, StrategyParams params, String reason, double markPx) {
        if (pos == null || !(markPx > 0d) || !Double.isFinite(markPx)) {
            return false;
        }
        StrategyParams p = params == null ? defaultParams() : params;
        ContractSpec contract = contractOf(repository.findMinOrder(pos.instId()));
        double entry = pos.entryPx() == null ? markPx : pos.entryPx();
        double coinQty = positionCoinQty(pos, contract, entry);
        if (!(coinQty > 0d)) {
            log.warn("强制平仓跳过 {}（{}）：无法换算币数量 sz={} notional={} ctVal={}",
                    pos.id(), pos.instId(), pos.sz(), pos.notionalUsd(), contract.ctVal());
            return false;
        }
        ShadowLedgerService.CloseResult settled = close(pos.strategyId(), p, pos, reason, markPx, StrategyParams.LONG.equals(pos.side()),
                p.slippageBps() / 10000d, false, coinQty);
        if (settled != null) {
            ledger.recordSnapshot(true);
            return true;
        }
        return false;
    }

    /** 最小下单量快照是否可用于记账（张数与每张名义都必须为正）。 */
    public static boolean usable(MinOrderRow minOrder) {
        return minOrder != null && minOrder.tradable() && minOrder.minSz() != null && minOrder.minSz() > 0d
                && minOrder.notionalPerContractUsd() != null && minOrder.notionalPerContractUsd() > 0d;
    }

    /**
     * 当前 OPEN 持仓的「币|方向|指纹」集合。
     *
     * <p>取不到（表还没有该列、或库抖动）时返回空集合：宁可少去重，也不能让整个影子 tick 挂掉。</p>
     */
    private Set<String> fingerprints() {
        try {
            List<String> keys = repository.openFingerprintKeys();
            return keys == null || keys.isEmpty() ? new HashSet<>() : new HashSet<>(keys);
        } catch (RuntimeException ex) {
            log.warn("读取影子参数指纹失败，本轮不做同参去重：{}", ex.toString());
            return new HashSet<>();
        }
    }

    /**
     * 本币本方向是否还没有同参持仓。
     *
     * <p>指纹为 null（历史行/参数不可用）时一律放行——去重是优化，不是正确性要求。</p>
     */
    private static boolean fingerprintFree(Set<String> openFingerprints, StrategyParams params, String instId,
            boolean longSide) {
        String fingerprint = ParamFingerprint.of(params);
        if (fingerprint == null) {
            return true;
        }
        return !openFingerprints.contains(fingerprintKey(instId, longSide, fingerprint));
    }

    private static String fingerprintKey(String instId, boolean longSide, String fingerprint) {
        return instId + "|" + (longSide ? StrategyParams.LONG : StrategyParams.SHORT) + "|" + fingerprint;
    }

    private boolean openPosition(ShadowStrategyRow strategy, StrategyParams params, String instId, double px,
            boolean longSide) {
        return openPosition(strategy, params, instId, px, longSide, null);
    }

    private boolean openPosition(ShadowStrategyRow strategy, StrategyParams params, String instId, double px,
            boolean longSide, Set<String> openFingerprints) {
        MinOrderRow minOrder = repository.findMinOrder(instId);
        if (!usable(minOrder)) {
            return false;
        }
        ContractSpec contract = contractOf(minOrder);
        if (!(contract.ctVal() > 0d)) {
            log.warn("影子开仓跳过 {}：合约乘数（ctVal）不可用，快照可能过期", instId);
            return false;
        }
        double slip = params.slippageBps() / 10000d;
        double entry = longSide ? px * (1d + slip) : px * (1d - slip);
        // 每张名义按实时成交价算（快照里的 refPx 可能过期数小时，会让名义系统性偏 3% 以上）
        double perContract = contract.perContractUsd(entry);
        if (!(perContract > 0d)) {
            return false;
        }
        // 与官方合约马丁机器人（contract_dca）同口径开首层：机器人首单保证金 initOrdAmt 有 2 USDT 的平台下限
        // （实测 initOrdAmt=1 被拒、=2 才建得出来），所以影子首层也按「2U 保证金（或最小张数所需保证金，取大者）
        // × 杠杆」折成张数。只按 minSz 开 1 张的话，真实机器人开 2U 保证金、影子名义可能只有 0.04U
        // （APE-USDT-SWAP ctVal=0.1、价 0.4），两边规模差几十倍，复盘无法对照。
        double sz;
        if (properties.strategy().trading().minLotSizing()) {
            double lot = contract.lotSz() > 0d ? contract.lotSz() : 1d;
            double minContracts = Math.max(minOrder.minSz(), lot);
            double initMargin = ShadowSizing.initMarginUsd(perContract, minContracts, params.leverage());
            sz = ShadowSizing.contractsForMargin(initMargin, perContract, params.leverage(), lot, minContracts);
        } else {
            sz = ShadowSizing.openContracts(minOrder.minSz(), targetNotional(params), contract.ctVal(), entry,
                    contract.lotSz(), false, contract.inverse());
        }
        if (sz <= 0d) {
            return false;
        }
        double notional = perContract * sz;
        if (!(notional > 0d) || !Double.isFinite(notional)) {
            return false;
        }
        double margin = notional / params.leverage();
        // 影子账本只做策略跟踪复盘，不再受真实账户余额约束（见类注释「与真实账户解耦」）
        double liq = ShadowMath.liqPrice(entry, longSide, params.leverage());
        long now = System.currentTimeMillis();
        String fingerprint = ParamFingerprint.of(params);
        double entryFee = Math.max(0d, params.feeTaker()) * notional;
        try {
            ledger.open(new ShadowLedgerService.OpenCommand(strategy.id(), instId,
                    longSide ? StrategyParams.LONG : StrategyParams.SHORT, longSide ? "buy" : "sell", sz, entry, px,
                    notional, params.leverage(), liq, margin, entryFee, fingerprint, "strategy:" + strategy.id(),
                    REASON_OPEN, "OPEN", null));
        } catch (ShadowLedgerService.InsufficientCashException ex) {
            skippedInsufficientCash++;
            return false;
        }
        if (openFingerprints != null && fingerprint != null) {
            openFingerprints.add(fingerprintKey(instId, longSide, fingerprint));
        }
        warnIfInconsistent(instId, notional, sz, contract.ctVal(), entry, contract.inverse());
        return true;
    }

    /**
     * 合约乘数快照：ctVal、lotSz（最小变动张数）与 inverse（是否币本位反向合约）。
     *
     * <p>ctVal <= 0 表示快照信息不足，此时<b>禁止</b>把 sz 当币数量参与盈亏计算。</p>
     *
     * <p>inverse=true 时（ctValCcy=USD）一张名义恒为 ctVal 美元、一张对应 ctVal/px 个币，
     * 与线性合约（一张 = ctVal 个币，名义 = ctVal×px）完全不同，混用会把名义放大几个数量级。</p>
     */
    private record ContractSpec(double ctVal, double lotSz, boolean inverse) {

        double perContractUsd(double px) {
            return ShadowSizing.perContractUsd(ctVal, px, inverse);
        }

        double coinQty(double contracts, double px) {
            return ShadowSizing.coinQty(contracts, ctVal, px, inverse);
        }

        double contracts(double coinQty, double px) {
            return ShadowSizing.contracts(coinQty, ctVal, px, inverse);
        }
    }

    private static ContractSpec contractOf(MinOrderRow minOrder) {
        boolean inverse = minOrder != null && ShadowSizing.isInverse(minOrder.ctValCcy());
        double ctVal = minOrder == null ? 0d
                : ShadowSizing.ctValue(minOrder.ctVal(), minOrder.notionalPerContractUsd(), minOrder.refPx(), inverse);
        double lot = minOrder == null || minOrder.lotSz() == null || minOrder.lotSz() <= 0d ? 1d : minOrder.lotSz();
        return new ContractSpec(ctVal, lot, inverse);
    }

    private static double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }

    private static double roundToLot(double contracts, double lotSz) {
        if (!(contracts > 0d) || !Double.isFinite(contracts)) {
            return 0d;
        }
        double lot = lotSz > 0d && Double.isFinite(lotSz) ? lotSz : 1d;
        double rounded = Math.round(contracts / lot) * lot;
        return rounded < lot ? lot : rounded;
    }

    /**
     * 持仓的币数量：以「名义 / 入场价」为准，张数 × ctVal 交叉校验。
     *
     * <p>历史账本里混进过币数量（DOGE sz=29014 而名义只有 2638），名义金额才是可信的敞口口径，
     * 所以不一致时用名义反算，并打一条 warn 留痕。</p>
     */
    private double positionCoinQty(ShadowPositionRow pos, ContractSpec contract, double entry) {
        double byNotional = pos.notionalUsd() != null && entry > 0d ? pos.notionalUsd() / entry : 0d;
        double bySz = contract.ctVal() > 0d ? contract.coinQty(pos.sz(), entry) : 0d;
        boolean consistent = ShadowSizing.notionalConsistent(
                pos.notionalUsd() == null ? 0d : pos.notionalUsd(), pos.sz(), contract.ctVal(), entry,
                contract.inverse());
        if (byNotional > 0d && !consistent) {
            if (inconsistentWarned.add(pos.id()) && inconsistentWarned.size() <= 20_000) {
                log.warn("影子持仓 {}（{}）张数与名义不一致：sz={} ctVal={} notional={} entry={}，按名义反算币数量 {}",
                        pos.id(), pos.instId(), pos.sz(), contract.ctVal(), pos.notionalUsd(), entry, byNotional);
            }
            return byNotional;
        }
        inconsistentWarned.remove(pos.id());
        return bySz > 0d ? bySz : byNotional;
    }

    private static void warnIfInconsistent(String instId, double notional, double sz, double ctVal, double px,
            boolean inverse) {
        if (!ShadowSizing.notionalConsistent(notional, sz, ctVal, px, inverse)) {
            log.warn("影子账本不变量告警 {}：notional={} 应约等于 sz({}) × 每张名义（ctVal={} px={} inverse={}）",
                    instId, notional, sz, ctVal, px, inverse);
        }
    }

    /**
     * 首层目标名义金额 = {@code initialMarginUsd × leverage}，与 {@code MartingaleBacktester.notionalFor(p, 1)}
     * 同一口径。
     *
     * <p>不能再用 {@code okx_strategy.capital_per_coin_usd}：它现在表示"这一币能动用的账户权益"，
     * 升为候选策略时会抬到峰值保证金（例如 3216U），按它下单会把首层名义放大 8 倍，与回测完全脱节。</p>
     */
    private double targetNotional(StrategyParams params) {
        double margin = params.initialMarginUsd();
        return margin > 0d ? margin * Math.max(1, params.leverage()) : 0d;
    }

    private record Outcome(boolean closed, boolean layered) {
    }

    /** strategyId 为空表示手工复制开仓的持仓（按 Trading 默认参数管理）。 */
    private Outcome manage(Long strategyId, StrategyParams params, ShadowPositionRow pos, double px, boolean longSide) {
        double entry = pos.entryPx() == null ? px : pos.entryPx();
        double sz = pos.sz();
        double slip = params.slippageBps() / 10000d;
        ContractSpec contract = contractOf(repository.findMinOrder(pos.instId()));
        // 缺名义金额时按「张数 × ctVal × 入场价」重建，绝不能再用 entry * sz（sz 是张数，量纲不同）
        double notional = pos.notionalUsd() != null && pos.notionalUsd() > 0d
                ? pos.notionalUsd()
                : contract.perContractUsd(entry) * sz;
        double leverage = pos.leverage() == null ? params.leverage() : pos.leverage();
        double margin = pos.marginUsd() == null ? notional / leverage : pos.marginUsd();
        double liq = pos.liqPx() == null ? ShadowMath.liqPrice(entry, longSide, leverage) : pos.liqPx();
        double coinQty = positionCoinQty(pos, contract, entry);
        if (!(coinQty > 0d)) {
            log.warn("影子持仓 {}（{}）无法换算币数量，本轮只跳过：sz={} notional={} ctVal={}",
                    pos.id(), pos.instId(), sz, pos.notionalUsd(), contract.ctVal());
            return new Outcome(false, false);
        }
        // 止损/盈亏一律按「币数量」计算：sz 是张数，直接喂进 ShadowMath 会把距离压缩 ctVal 倍
        double stop = ShadowMath.stopPrice(entry, longSide, params.stopLossPct(), margin, coinQty);
        double takeProfit = ShadowMath.takeProfitPrice(entry, longSide, params.takeProfitPct());

        // 1) 强平（逐仓：最多亏掉该仓位保证金）
        if (longSide ? px <= liq : px >= liq) {
            close(strategyId, params, pos, "LIQUIDATION", px, longSide, slip, true, coinQty);
            return new Outcome(true, false);
        }
        // 2) 止损
        if (longSide ? px <= stop : px >= stop) {
            close(strategyId, params, pos, "SL", px, longSide, slip, false, coinQty);
            return new Outcome(true, false);
        }
        // 3) 逆势加仓（马丁）：与官方「合约马丁机器人」同口径 —— 加仓间距 pxSteps 逐层递增
        //    （pxStepsMult=1 时第 k 层的触发距离是 k × layerStepPct，从首层入场价算起）。
        //    旧实现对每一层都用同一个 layerStepPct 判据，一旦跌破首层阈值，之后每个 tick 都会再加一层。
        int layers = pos.layersCount() != null && pos.layersCount() > 0 ? pos.layersCount()
                : Math.max(1, repository.countLayers(strategyId, pos.instId(), pos.openedAt()));
        double adversePct = longSide ? (entry - px) / entry * 100d : (px - entry) / entry * 100d;
        double layerStepPct = params.layerStepPct() * (layers + 1);
        if (layers < params.maxLayers() && adversePct >= layerStepPct) {
            double base = ShadowMath.baseNotional(notional, params.layerScale(), layers);
            double addNotional = ShadowMath.layerNotional(base, params.layerScale(), layers + 1);
            double addPx = longSide ? px * (1d + slip) : px * (1d - slip);
            double addCoinQty = addNotional / addPx;
            // min-lot-sizing=true 时与回测 minLotOnly 同口径：首层 minSz 张，加仓层 = minSz × layerScale^(层-1) 张。
            // 不走这条分支的话，影子首层按 minSz 记账、加仓层却按「目标名义/价格」反算，两者会差出几十倍
            // （AI-USDT-SWAP 首层 1 张，加仓层算出 2 张但名义仍按 100U 记，账本和回测对不上）。
            if (properties.strategy().trading().minLotSizing() && contract.ctVal() > 0d) {
                MinOrderRow layerMin = repository.findMinOrder(pos.instId());
                double minSz = layerMin == null || layerMin.minSz() == null ? 0d : layerMin.minSz();
                if (minSz > 0d) {
                    double lot = contract.lotSz() > 0d ? contract.lotSz() : 1d;
                    double minContracts = Math.max(minSz, lot);
                    double perContract = contract.perContractUsd(addPx);
                    int lev = Math.max(1, (int) Math.round(leverage));
                    // 官方机器人的加仓单金额 safetyOrdAmt = initOrdAmt × volMult，之后每层再 × volMult，
                    // 即第 k 层保证金 = initOrdAmt × layerScale^(k-1)；影子按同一序列折算张数。
                    double initMargin = ShadowSizing.initMarginUsd(perContract, minContracts, lev);
                    double layerMargin = initMargin * Math.pow(Math.max(1d, params.layerScale()), Math.max(0, layers));
                    double layerContracts = ShadowSizing.contractsForMargin(layerMargin, perContract, lev, lot,
                            minContracts);
                    if (layerContracts > 0d) {
                        addCoinQty = contract.coinQty(layerContracts, addPx);
                        addNotional = perContract * layerContracts;
                    }
                }
            }
            // 账户权益闸门：与 MartingaleBacktester 用同一判据（ShadowMath#allowsLayer）——
            // 已用保证金 + 新层保证金必须落在「账户权益 + 已实现盈亏」的 95% 以内，否则这一层不开。
            // 没有它影子会一直加到 8 层（峰值名义 3000U+），而策略推荐资金只有 100U，回测与实盘对不上。
            // 唯一闸门是本币权益（含已实现盈亏），与回测同口径；真实账户余额不再参与。
            boolean headroom = ShadowMath.allowsLayer(params.accountCapitalUsd(),
                    repository.realizedPnl(strategyId, pos.instId()), margin, addNotional / leverage);
            if (headroom && addCoinQty > 0d && Double.isFinite(addCoinQty)) {
                double newCoinQty = coinQty + addCoinQty;
                // 落库的张数必须由币数量反算（不再把币数量写进 sz 字段）
                double addSz = contract.ctVal() > 0d
                        ? roundToLot(contract.contracts(addCoinQty, addPx), contract.lotSz())
                        : addCoinQty;
                double newSz = contract.ctVal() > 0d
                        ? roundToLot(contract.contracts(newCoinQty, addPx), contract.lotSz())
                        : newCoinQty;
                if (addSz > 0d && newSz > 0d && Double.isFinite(addSz) && Double.isFinite(newSz)) {
                    double newNotional = notional + addNotional;
                    double newAvg = ShadowMath.mergeAverage(notional, entry, addNotional, addPx);
                    double newMargin = newNotional / leverage;
                    double newLiq = ShadowMath.liqPrice(newAvg, longSide, leverage);
                    double newUnrealized = ShadowMath.unrealized(newAvg, px, newCoinQty, longSide);
                    double addFee = Math.max(0d, params.feeTaker()) * addNotional;
                    double oldFee = pos.feeUsd() == null ? 0d : pos.feeUsd();
                    try {
                        ledger.add(new ShadowLedgerService.AddCommand(pos.id(), strategyId, pos.instId(),
                                longSide ? "buy" : "sell", addSz, addPx, px, newUnrealized, newNotional, newMargin,
                                newLiq, layers + 1, addNotional, addFee, oldFee + addFee));
                    } catch (ShadowLedgerService.InsufficientCashException ex) {
                        skippedInsufficientCash++;
                        headroom = false;
                    }
                    if (!headroom) {
                        // 现金不足时这一层不加，继续走止盈/超时/仅刷新标记
                    } else {
                    warnIfInconsistent(pos.instId(), newNotional, newSz, contract.ctVal(), newAvg,
                            contract.inverse());
                    return new Outcome(false, true);
                    }
                }
            }
        }
        // 4) 止盈
        if (longSide ? px >= takeProfit : px <= takeProfit) {
            close(strategyId, params, pos, "TP", px, longSide, slip, false, coinQty);
            return new Outcome(true, false);
        }
        // 5) 超时
        if (pos.openedAt() != null) {
            long heldHours = Duration.between(pos.openedAt(), OffsetDateTime.now()).toHours();
            if (heldHours >= params.maxHoldHours()) {
                close(strategyId, params, pos, "TIMEOUT", px, longSide, slip, false, coinQty);
                return new Outcome(true, false);
            }
        }
        repository.markPosition(pos.id(), px, ShadowMath.unrealized(entry, px, coinQty, longSide));
        return new Outcome(false, false);
    }

    private ShadowLedgerService.CloseResult close(Long strategyId, StrategyParams params, ShadowPositionRow pos, String reason, double px,
            boolean longSide, double slip, boolean liquidated, double coinQty) {
        double exit = longSide ? px * (1d - slip) : px * (1d + slip);
        double entry = pos.entryPx() == null ? exit : pos.entryPx();
        double notional = pos.notionalUsd() == null ? coinQty * entry : pos.notionalUsd();
        double gross = ShadowMath.unrealized(entry, exit, coinQty, longSide);
        // 与 MartingaleBacktester.settle 对齐：开仓吃单 + 平仓按原因（止盈是限价=挂单）双边手续费
        // + 按持仓时长摊的资金费。影子拿不到 bar 振幅，滑点仍按参数固定值（tick 级没有 K 线）。
        double exitFee = Math.max(0d, "TP".equals(reason) ? params.feeMaker() : params.feeTaker()) * notional;
        double hours = pos.openedAt() == null ? 0d
                : Duration.between(pos.openedAt(), OffsetDateTime.now()).toMinutes() / 60d;
        double funding = Math.max(0d, params.fundingPer8hPct()) / 100d * notional * (hours / 8d);
        double margin = pos.marginUsd() == null ? 0d : pos.marginUsd();
        double entryFeeTotal = pos.feeUsd() == null ? 0d : pos.feeUsd();
        long now = System.currentTimeMillis();
        java.time.OffsetDateTime blockedUntil = null;
        if (!liquidated && ("MANUAL_CLOSE".equals(reason) || "CLOSE_ALL".equals(reason))) {
            blockedUntil = java.time.OffsetDateTime.ofInstant(
                    java.time.Instant.ofEpochMilli(now + Math.max(0L, ledger.manualCloseCooldownMinutes()) * 60_000L),
                    java.time.ZoneOffset.UTC);
        }
        ShadowLedgerService.CloseResult result = ledger.close(new ShadowLedgerService.CloseCommand(pos.id(),
                strategyId, pos.instId(), longSide ? "sell" : "buy", pos.sz(), exit, px, notional, gross, exitFee,
                funding, margin, entryFeeTotal, reason, liquidated, blockedUntil));
        return result;
    }

    // ---------------------------------------------------------------- 行情 / 快照

    /** 一次拿全部 SWAP 最新价（/api/v5/market/tickers?instType=SWAP）。 */
    private Map<String, Double> prices() {
        Map<String, Double> out = new LinkedHashMap<>(600);
        for (JsonNode node : client.getTickers("SWAP")) {
            String instId = text(node, "instId");
            if (instId == null) {
                continue;
            }
            Double px = number(node, "last");
            if (px == null || px <= 0d) {
                px = number(node, "bidPx");
            }
            if (px == null || px <= 0d) {
                px = number(node, "askPx");
            }
            if (px != null && px > 0d) {
                out.put(instId, px);
            }
        }
        return out;
    }

    private void snapshot(boolean force) {
        ledger.recordSnapshot(force);
    }

    // ---------------------------------------------------------------- 参数解析

    /**
     * 策略参数 + 账户权益：params JSON 里没有 accountCapitalUsd 的老策略，退回
     * {@code okx_strategy.capital_per_coin_usd}（每币分配资金就是这一币能动用的权益）。
     */
    private StrategyParams paramsOf(ShadowStrategyRow strategy) {
        StrategyParams params = paramsFromJson(strategy.paramsJson());
        double configured = strategy.capitalPerCoinUsd() == null ? 0d : strategy.capitalPerCoinUsd();
        if (!(configured > params.accountCapitalUsd())) {
            return params;
        }
        return new StrategyParams(params.side(), params.initialMarginUsd(), params.leverage(), params.maxLayers(),
                params.layerStepPct(), params.layerScale(), params.takeProfitPct(), params.stopLossPct(),
                params.maxHoldHours(), params.feeTaker(), params.feeMaker(), params.fundingPer8hPct(),
                params.slippageBps(), configured);
    }

    private List<String> universeOf(ShadowStrategyRow strategy) {
        if (strategy.universeJson() == null || strategy.universeJson().isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        try {
            JsonNode node = objectMapper.readTree(strategy.universeJson());
            JsonNode ids = node == null ? null : node.get("instIds");
            if (ids != null && ids.isArray()) {
                for (JsonNode id : ids) {
                    if (id != null && id.isTextual() && !id.asString().isBlank()) {
                        out.add(id.asString().trim());
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.warn("影子策略 {} 的 universe 解析失败：{}", strategy.name(), ex.toString());
        }
        return out;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static Double number(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        try {
            double parsed = value.asDouble();
            return Double.isFinite(parsed) ? parsed : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String firstText(JsonNode node, String fallback, String... fields) {
        for (String field : fields) {
            String value = text(node, field);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return fallback;
    }

    private static double firstNumber(JsonNode node, double fallback, String... fields) {
        for (String field : fields) {
            Double value = number(node, field);
            if (value != null) {
                return value;
            }
        }
        return fallback;
    }
}
