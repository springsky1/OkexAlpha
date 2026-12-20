package com.okexalpha.service.strategy.screener;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.ScreenRow;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.error.ConflictException;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.error.UnprocessableException;
import com.okexalpha.repository.EntrySignalRepository;
import com.okexalpha.repository.ScreenRealBotRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.service.strategy.live.GateReport;
import com.okexalpha.service.strategy.live.TradingGate;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.service.strategy.shadow.ShadowQueryService;
import com.okexalpha.web.dto.ShadowOpenRequest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 筛选结果的「开单」半步：把一次快照里排在前面的通过者变成待采纳信号（PENDING），
 * 并在人工采纳（take）时按<b>最低可开张数</b>开一笔影子单。
 *
 * <p>为什么信号与开单分两次：筛出来只说明「这个币现在值得开」，到底开不开由人决定。
 * 信号带 TTL，过期自动落 EXPIRED，避免隔了一天再拿旧价去开单。</p>
 *
 * <p>为什么 sz 传 null：{@link ShadowEngine#openManual} 在 sz 为空时只开 minSz 张，
 * 与真实单的最小可开金额同口径；筛出来的币里很多最小名义只有几 U，按「每币额度 ÷ 价格」反算
 * 会得到远大于 minSz 的仓位，把影子账本的作用夸大成噪声。要加额度等 v2 再说。</p>
 *
 * <p>v1 只开影子单：真实单仍走既有的 {@code POST /api/v1/strategy/bot/create}，
 * 因此 {@link TradingGate} 的结果只作为 {@code gate} 字段展示，不参与拦截——
 * SHADOW 模式下 gate 的 MODE 检查恒 BLOCK，拿它拦截会让每一次采纳都失败。</p>
 */
@Service
public class EntrySignalService {

    private static final Logger log = LoggerFactory.getLogger(EntrySignalService.class);

    /** 配置里没写规则时的默认值：无条件下发信号。 */
    public static final String DEFAULT_RULE = "ALWAYS_IN";

    /** 一条信号最多压住多少条同名待采纳信号（去重窗口）。 */
    private static final int PENDING_SCAN_LIMIT = 500;

    private final EntrySignalRepository signalRepository;
    /** 真实马丁开单记录（可缺省）：有成功真实单的信号不能再采纳进影子账本。 */
    private final ScreenRealBotRepository screenRealBotRepository;
    private final ShadowQueryService shadowQueryService;
    private final ShadowRepository shadowRepository;
    private final ShadowEngine shadowEngine;
    private final TradingGate tradingGate;
    private final OkxProperties properties;
    private final Clock clock;

    @Autowired
    public EntrySignalService(EntrySignalRepository signalRepository, ShadowQueryService shadowQueryService,
                              ShadowRepository shadowRepository, ShadowEngine shadowEngine,
                              TradingGate tradingGate, OkxProperties properties,
                              ScreenRealBotRepository screenRealBotRepository) {
        this(signalRepository, shadowQueryService, shadowRepository, shadowEngine, tradingGate, properties,
                Clock.systemUTC(), screenRealBotRepository);
    }

    public EntrySignalService(EntrySignalRepository signalRepository, ShadowQueryService shadowQueryService,
                              ShadowRepository shadowRepository, ShadowEngine shadowEngine,
                              TradingGate tradingGate, OkxProperties properties, Clock clock) {
        this(signalRepository, shadowQueryService, shadowRepository, shadowEngine, tradingGate, properties, clock, null);
    }

    public EntrySignalService(EntrySignalRepository signalRepository, ShadowQueryService shadowQueryService,
                              ShadowRepository shadowRepository, ShadowEngine shadowEngine,
                              TradingGate tradingGate, OkxProperties properties, Clock clock,
                              ScreenRealBotRepository screenRealBotRepository) {
        this.signalRepository = signalRepository;
        this.screenRealBotRepository = screenRealBotRepository;
        this.shadowQueryService = shadowQueryService;
        this.shadowRepository = shadowRepository;
        this.shadowEngine = shadowEngine;
        this.tradingGate = tradingGate;
        this.properties = properties;
        this.clock = clock;
    }

    /** 公开的采纳结果：信号本身、开出的影子仓位、门禁快照（只展示）。 */
    public record TakeResult(EntrySignalRow signal, Map<String, Object> position,
                             Map<String, Object> gate) {
    }

    /** 把过期的 PENDING 信号落成 EXPIRED，返回改动行数。读列表前先调一次。 */
    public int expireOverdue() {
        return signalRepository.expireOverdue(clock.millis());
    }

    /** 最近的信号：先冲掉过期，再按时间倒序取。 */
    public List<EntrySignalRow> recent(String status, int limit) {
        expireOverdue();
        return signalRepository.recent(status, limit);
    }

    /** 点查一条信号。 */
    public EntrySignalRow find(long id) {
        return signalRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("entry signal " + id + " not found"));
    }

    /**
     * 为一次快照下发信号：passedRows 应当已经按 rank 升序排好，现场只取前 topN 条。
     *
     * <p>去重口径：同一 instId 已有一条 PENDING 信号时跳过，避免连续几轮筛选把同一个币压成多条
     * 待采纳；不同 instId 各自独立。</p>
     *
     * <p>落选行一律跳过：调用方本来就只传通过者，这里再挡一道，免得将来别处把整张明细丢进来
     * 时给被硬过滤掉的币开了单。</p>
     *
     * @return 真正写入的信号，按 passedRows 顺序
     */
    public List<EntrySignalRow> emit(long snapshotId, List<ScreenRow> passedRows, String side, String rule,
                                     long ttlMs, int topN) {
        if (passedRows == null || passedRows.isEmpty() || topN <= 0) {
            return List.of();
        }
        String resolvedRule = rule == null || rule.isBlank() ? DEFAULT_RULE : rule.trim();
        if (!DEFAULT_RULE.equals(resolvedRule)) {
            // v1 只实现 ALWAYS_IN：BREAKOUT / EMA_CROSS 的求值器还长在回测器里，
            // 抽出来之前宁可不发信号，也不要发一条没人能证明的「突破」信号。
            log.warn("screener: entry-rule={} 尚未实现，本轮不下发信号（v1 只支持 {}）", resolvedRule,
                    DEFAULT_RULE);
            return List.of();
        }
        long nowMs = clock.millis();
        Set<String> pending = new HashSet<>();
        for (EntrySignalRow row : signalRepository.recent(EntrySignalRow.PENDING, PENDING_SCAN_LIMIT)) {
            pending.add(row.instId());
        }
        List<EntrySignalRow> created = new ArrayList<>();
        int emitted = 0;
        for (ScreenRow row : passedRows) {
            if (emitted >= topN) {
                break;
            }
            if (!row.passed() || !pending.add(row.instId())) {
                continue;
            }
            EntrySignalRow signal = new EntrySignalRow(0L, snapshotId, row.instId(), side, resolvedRule,
                    row.score(), row.rank(), shadowEngine.lastPrice(row.instId()), nowMs, ttlMs,
                    EntrySignalRow.PENDING, null, null);
            long id = signalRepository.insert(signal);
            created.add(new EntrySignalRow(id, signal.snapshotId(), signal.instId(), signal.side(),
                    signal.rule(), signal.score(), signal.rank(), signal.priceAtSignal(), signal.signalTsMs(),
                    signal.ttlMs(), signal.status(), signal.rejectReason(), signal.shadowPositionId()));
            emitted++;
        }
        return created;
    }

    /**
     * 采纳一条信号：名额 / 预算 / 重复持仓三项本地校验通过后，开一笔影子单并把信号置 TAKEN。
     *
     * <p>顺序是先开仓再 markTaken：markTaken 是 {@code WHERE status='PENDING'} 的条件更新，
     * 返回 0 说明并发里输了，此时必须把刚开的影子单平掉再抛冲突，否则会多出一笔没人认领的仓位。</p>
     */
    public TakeResult take(long id) {
        long nowMs = clock.millis();
        signalRepository.expireOverdue(nowMs);
        EntrySignalRow signal = find(id);
        if (screenRealBotRepository != null && screenRealBotRepository.existsActiveForSignal(id)) {
            throw new ConflictException("该信号已开真实马丁机器人，不能再采纳到影子账本");
        }
        if (!EntrySignalRow.PENDING.equals(signal.status())) {
            throw new ConflictException("signal " + id + " 已经是 " + signal.status() + "，不能再采纳");
        }
        OkxProperties.Strategy.Screener cfg = screenerConfig();
        List<ShadowPositionRow> open = shadowRepository.openPositions();
        boolean sameInst = open.stream().anyMatch(p -> signal.instId().equals(p.instId()));
        if (sameInst) {
            throw new ConflictException("影子账本里已经有 " + signal.instId() + " 的持仓，先平掉再采纳");
        }
        if (cfg.maxPositions() > 0 && open.size() >= cfg.maxPositions()) {
            throw new ConflictException("影子名额已满 " + open.size() + "/" + cfg.maxPositions()
                    + "，先平掉一笔再采纳");
        }
        double requiredMargin = requiredMarginUsd(signal.instId());
        double openMargin = shadowRepository.totalOpenMargin();
        if (cfg.capitalUsd() > 0d && openMargin + requiredMargin > cfg.capitalUsd()) {
            throw new UnprocessableException("预算不足：已占用 " + round2(openMargin) + "U + 本笔 "
                    + round2(requiredMargin) + "U > capital-usd " + round2(cfg.capitalUsd()) + "U");
        }
        GateReport gate = tradingGate.evaluate();
        Map<String, Object> opened = shadowQueryService.open(new ShadowOpenRequest(
                signal.instId(), lower(signal.side()), null, signal.priceAtSignal(), null, null,
                ShadowOpenRequest.Params.empty()));
        long positionId = positionId(opened);
        if (signalRepository.markTaken(id, positionId) == 0) {
            // 并发里输了：刚开的影子单没人认领，平掉再报冲突。
            try {
                shadowQueryService.closePosition(positionId);
            } catch (RuntimeException e) {
                log.warn("screener: signal={} 采纳并发冲突，平仓 {} 失败：{}", id, positionId, e.getMessage());
            }
            throw new ConflictException("signal " + id + " 已被采纳（并发），本次开的影子单已撤销");
        }
        EntrySignalRow taken = find(id);
        Map<String, Object> gateView = new LinkedHashMap<>();
        gateView.put("mode", gate.mode());
        gateView.put("liveAllowed", gate.liveAllowed());
        gateView.put("blockers", gate.blockers());
        gateView.put("note", "v1 只开影子单；gate 仅展示，不拦截");
        @SuppressWarnings("unchecked")
        Map<String, Object> position = (Map<String, Object>) opened.get("position");
        return new TakeResult(taken, position, gateView);
    }

    private OkxProperties.Strategy.Screener screenerConfig() {
        OkxProperties.Strategy strategy = properties.strategy();
        OkxProperties.Strategy.Screener cfg = strategy == null ? null : strategy.screener();
        if (cfg == null) {
            throw new IllegalStateException("okx.strategy.screener 配置缺失，无法采纳信号");
        }
        return cfg;
    }

    /** 本笔按最低可开张数开出去要占用多少保证金：名义 ÷ 默认杠杆。 */
    private double requiredMarginUsd(String instId) {
        MinOrderRowView view = minOrderView(instId);
        if (view == null) {
            throw new UnprocessableException("没有 " + instId + " 的最小开仓快照，先刷新 min-order");
        }
        return view.notionalPerContractUsd * view.minSz / ShadowEngine.DEFAULT_LEVERAGE;
    }

    private MinOrderRowView minOrderView(String instId) {
        com.okexalpha.domain.MinOrderRow row = shadowRepository.findMinOrder(instId);
        if (!ShadowEngine.usable(row)) {
            return null;
        }
        return new MinOrderRowView(row.minSz(), row.notionalPerContractUsd());
    }

    private record MinOrderRowView(double minSz, double notionalPerContractUsd) {
    }

    private static long positionId(Map<String, Object> opened) {
        Object position = opened == null ? null : opened.get("position");
        if (position instanceof Map<?, ?> map && map.get("id") instanceof Number id) {
            return id.longValue();
        }
        throw new IllegalStateException("shadow open 返回体里没有 position.id：" + opened);
    }

    private static String lower(String side) {
        return side == null ? null : side.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }
}