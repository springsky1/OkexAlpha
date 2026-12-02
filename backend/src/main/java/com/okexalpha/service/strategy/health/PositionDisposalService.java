package com.okexalpha.service.strategy.health;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.config.TradingModeHolder;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.error.UnprocessableException;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthActionLogRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.service.account.AccountService;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.service.sync.PositionTierService;
import com.okexalpha.strategy.health.CoinProfileService;
import com.okexalpha.strategy.health.HealthAction;
import com.okexalpha.strategy.health.HealthLevel;
import com.okexalpha.strategy.health.HealthObjectKind;

import tools.jackson.databind.JsonNode;

/**
 * 单笔真实持仓的处置通道：把「体检说该平」变成「真的平掉」，并且只平该平的那一笔。
 *
 * <p>为什么需要它：体检能给结论，但结论落到人手上之前还缺一步——下单。这一步恰恰最危险，
 * 所以这里刻意做得很窄：一次只平一个 instId 的一个方向，不做批量、不做定时、不碰机器人。</p>
 *
 * <p>三条闸门，都是「宁可不动」的方向：</p>
 * <ol>
 *   <li><b>确认口令</b>：没有 {@link #CONFIRM_CLOSE} 一律拒绝。平仓不可撤销，误点一次就是真金白银；
 *       这和 {@code LiveTradingService.CONFIRM_REAL} 是同一套理由。</li>
 *   <li><b>强平底线</b>：距强平价小于 {@code 2×mmr×lever} 时拒绝执行，而且<b>不提供绕过参数</b>。
 *       这时保证金已经吃不住市价单的滑点，本工具打出去大概率是把仓位打成负权益再被强平，
 *       比不动更糟。这种仓位只能去交易所手工处理（或者干脆让它强平，至少不额外付滑点）。</li>
 *   <li><b>流动性闸</b>：当前点差同时大于 2 倍中位和 P99 时拒绝（薄盘市价平仓的滑点可能超过止损本身）。
 *       这一条允许用 {@code force=true} 绕过——因为盘口可能是瞬时抽风，人得留一条强制通道；
 *       绕过会写进动作流水。</li>
 * </ol>
 *
 * <p>机器人仓位单独拦：{@code close-position} 平掉机器人那一层之后，官方马丁会按层位继续买回来，
 * 等于用市价单给机器人做了一次亏本换手。正确做法是停机器人（它会撤挂单并平掉剩余仓位），
 * 所以这里直接拒绝并给出该走的路。</p>
 *
 * <p>影子仓位不走这里：影子是本地账本，平仓由 {@code ShadowEngine.forceClose} 完成，和交易所无关。</p>
 */
@Service
public class PositionDisposalService {

    /** 平仓确认口令；与 {@code LiveTradingService.CONFIRM_REAL} 一样是「手滑保护」而不是权限控制。 */
    public static final String CONFIRM_CLOSE = "CONFIRM-CLOSE-POSITION";

    /** 停止机器人的确认口令；与平仓分开，避免「想平一笔仓」的复制粘贴顺手停掉一台机器人。 */
    public static final String CONFIRM_STOP_BOT = "CONFIRM-STOP-BOT";

    /** 默认操作人标识；写进 okx_health_action_log，用来区分人工处置与体检自动处置（SYSTEM）。 */
    public static final String OPERATOR_DEFAULT = "WEB";

    /** 体检没有给出结论时的人工处置，记在这条规则名下，避免 action_log 的 rule 列出现空值。 */
    public static final String RULE_MANUAL = "MANUAL";

    /** 距强平价低于 2×mmr×lever 视为「已经贴到强平」，拒绝执行。这个倍数没有可调参数，故意写死。 */
    private static final double LIQ_FLOOR_MULTIPLE = 2d;

    /** 当前点差 > 该倍数 × 中位点差，且 > P99 时视为流动性恶化。 */
    private static final double SPREAD_MULTIPLE = 2d;

    /** 拿不到分层保证金率时用的保底值（与 ShadowMath / StressEngine 一致）。 */
    private static final double DEFAULT_MMR = 0.005d;

    private static final double PERCENT = 100d;

    private static final String POS_MODE_LONG_SHORT = "long_short_mode";

    private static final Logger log = LoggerFactory.getLogger(PositionDisposalService.class);

    private final OkxTradeClient tradeClient;
    private final AccountService accountService;
    private final OkxProperties properties;
    private final CoinProfileService coinProfileService;
    private final PositionTierService positionTierService;
    private final HealthStateRepository stateRepository;
    private final HealthActionLogRepository actionLog;
    private final DcaBotRepository dcaBotRepository;

    public PositionDisposalService(OkxTradeClient tradeClient, AccountService accountService,
            OkxProperties properties, CoinProfileService coinProfileService,
            PositionTierService positionTierService, HealthStateRepository stateRepository,
            HealthActionLogRepository actionLog, DcaBotRepository dcaBotRepository) {
        this.tradeClient = tradeClient;
        this.accountService = accountService;
        this.properties = properties;
        this.coinProfileService = coinProfileService;
        this.positionTierService = positionTierService;
        this.stateRepository = stateRepository;
        this.actionLog = actionLog;
        this.dcaBotRepository = dcaBotRepository;
    }

    /** 交易所侧的一笔真实持仓。净持仓模式下 posSide 为 net，方向由 contracts 的正负决定。 */
    public record Position(String instId, String posSide, boolean longSide, String mgnMode, double contracts,
            double avgPx, double markPx, double liqPx, double leverage, double notionalUsd, double marginUsd,
            double unrealizedPnlUsd, double distToLiqPct, double mmr, String botAlgoId) {
    }

    /** 一条处置建议：体检怎么看这个仓 + 这个仓现在能不能被本工具平掉。 */
    public record Suggestion(String instId, String posSide, String level, List<String> rules, String advice,
            boolean executable, String blockedReason, Position position) {
    }

    // ------------------------------------------------------------------ 清单

    /**
     * 当前所有真实持仓 + 体检结论，按严重程度倒序。
     *
     * <p>只列「真的有仓位」的币：没有仓位的币谈不上处置，它们的 CRITICAL 属于组合/机器人层面的问题，
     * 在健康度页面看，不混进处置清单——否则清单一长，人就不看了。</p>
     */
    public List<Suggestion> suggestions() {
        List<Position> positions = realPositions();
        Map<String, List<String>> rulesByInst = blockingRulesByInst();
        Map<String, String> botByKey = botOwnership();
        List<Suggestion> out = new ArrayList<>(positions.size());
        for (Position raw : positions) {
            Position pos = withBot(raw, botByKey);
            List<String> rules = rulesByInst.getOrDefault(pos.instId(), List.of());
            String level = worstLevel(pos.instId());
            String blocked = blockedReason(pos, false);
            out.add(new Suggestion(pos.instId(), pos.posSide(), level, rules, adviceOf(rules, level),
                    blocked == null, blocked, pos));
        }
        out.sort((a, b) -> {
            int bySeverity = Integer.compare(HealthLevel.severity(b.level()), HealthLevel.severity(a.level()));
            if (bySeverity != 0) {
                return bySeverity;
            }
            int byDistance = Double.compare(a.position().distToLiqPct(), b.position().distToLiqPct());
            return byDistance != 0 ? byDistance : a.instId().compareTo(b.instId());
        });
        return out;
    }

    /** 单个 instId 的建议；没有真实持仓时抛 422（不是 404：币是存在的，只是没仓）。 */
    public Suggestion suggestion(String instId) {
        if (instId == null || instId.isBlank()) {
            throw new BadRequestException("instId 不能为空");
        }
        String target = instId.trim().toUpperCase(Locale.ROOT);
        for (Suggestion s : suggestions()) {
            if (s.instId().equals(target)) {
                return s;
            }
        }
        throw new UnprocessableException("该币当前没有真实持仓，无需处置：" + target);
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 平掉一笔真实持仓。
     *
     * @param instId   合约
     * @param posSide  方向（long / short / net）；该币只有一笔持仓时可传 null 让服务自己认
     * @param confirm  必须等于 {@link #CONFIRM_CLOSE}
     * @param force    绕过流动性闸（不能绕过强平底线）；绕过会写进动作流水
     * @param operator 操作人标识，缺省 WEB
     * @param note     备注，写进动作流水
     */
    public Map<String, Object> dispose(String instId, String posSide, String confirm, Boolean force,
            String operator, String note) {
        if (!CONFIRM_CLOSE.equals(confirm)) {
            throw new BadRequestException("平仓需要二次确认：confirm=" + CONFIRM_CLOSE);
        }
        if (!properties.strategy().trading().enabled()) {
            throw new UnprocessableException("okx.strategy.trading.enabled=false，交易通道已关闭，不能平仓");
        }
        String mode = TradingModeHolder.effectiveOr(properties.strategy().trading().mode());
        Position pos = resolve(instId, posSide);
        boolean forced = Boolean.TRUE.equals(force);
        String blocked = blockedReason(pos, forced);
        if (blocked != null) {
            throw new UnprocessableException(blocked);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("instId", pos.instId());
        body.put("mgnMode", pos.mgnMode() == null || pos.mgnMode().isBlank() ? "isolated" : pos.mgnMode());
        body.put("autoCxl", Boolean.FALSE);
        // 净持仓模式下传 posSide 会被上游拒绝；单向持仓模式必须传，否则平错方向。
        boolean longShortMode = POS_MODE_LONG_SHORT.equals(posMode());
        if (longShortMode && pos.posSide() != null && !pos.posSide().isBlank()) {
            body.put("posSide", pos.posSide());
        }

        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("instId", pos.instId());
        metric.put("posSide", pos.posSide());
        metric.put("contracts", pos.contracts());
        metric.put("leverage", pos.leverage());
        metric.put("notionalUsd", pos.notionalUsd());
        metric.put("unrealizedPnlUsd", pos.unrealizedPnlUsd());
        metric.put("distToLiqPct", round(pos.distToLiqPct()));
        metric.put("spreadBps", coinProfileService.currentSpreadBps(pos.instId()));
        metric.put("mode", mode);
        metric.put("forced", forced);
        metric.put("request", body);

        List<JsonNode> data;
        try {
            data = tradeClient.closePosition(body);
        } catch (RuntimeException ex) {
            // 平仓失败必须留痕：否则「我以为平了」和「其实没平」在页面上没有区别。
            actionLog.insert(HealthObjectKind.COIN, pos.instId(), ruleOf(pos.instId()), HealthAction.CLOSE_ALL,
                    "平仓被上游拒绝：" + ex.getMessage(), metric, operator(operator));
            throw ex;
        }

        metric.put("response", data);
        actionLog.insert(HealthObjectKind.COIN, pos.instId(), ruleOf(pos.instId()), HealthAction.CLOSE_ALL,
                reason(mode, forced, note), metric, operator(operator));
        log.info("真人平仓：{} {} 张 {} 倍，距强平 {}%，模式 {}，强制 {}，操作人 {}", pos.instId(),
                round(pos.contracts()), round(pos.leverage()), round(pos.distToLiqPct()), mode, forced,
                operator(operator));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instId", pos.instId());
        out.put("posSide", pos.posSide());
        out.put("contracts", pos.contracts());
        out.put("distToLiqPct", round(pos.distToLiqPct()));
        out.put("forced", forced);
        out.put("mode", mode);
        out.put("request", body);
        out.put("data", data);
        return out;
    }

    // ------------------------------------------------------------------ 停机器人

    /**
     * 停掉一台官方合约马丁机器人。
     *
     * <p>为什么单独开一个入口而不是复用 {@code /strategy/bot/stop}：那个端点只透传官方接口，
     * 停完本地账本还认为它在跑，健康度会继续对着一个已经死掉的机器人报结论（DCA_VANISHED），
     * 而且动作流水里不会留下「人停的」这条记录。这里停完立刻关账，两件事一起做。</p>
     *
     * <p>官方 stop 的语义要说清楚：它<b>撤掉所有未成交的加仓单，并按市价卖掉剩余仓位</b>。
     * 所以这一步等价于 CLOSE_ALL，不是「暂停加仓」——调用方必须知道自己按的是平仓键。</p>
     */
    public Map<String, Object> stopBot(String algoId, String confirm, String operator, String note) {
        if (!CONFIRM_STOP_BOT.equals(confirm)) {
            throw new BadRequestException("停止机器人需要二次确认：confirm=" + CONFIRM_STOP_BOT);
        }
        if (!properties.strategy().trading().enabled()) {
            throw new UnprocessableException("okx.strategy.trading.enabled=false，交易通道已关闭，不能停机器人");
        }
        if (algoId == null || algoId.isBlank()) {
            throw new BadRequestException("algoId 不能为空");
        }
        String id = algoId.trim();
        DcaBotRow bot = dcaBotRepository.find(id);
        if (bot == null) {
            throw new UnprocessableException("本地账本里没有这台机器人（可能从未对账过）：" + id);
        }
        if (!bot.live()) {
            throw new UnprocessableException("该机器人已不在运行（state=" + bot.state() + "），无需停止：" + id);
        }
        String instId = bot.instId();
        if (instId == null || instId.isBlank()) {
            throw new UnprocessableException("该机器人账本里没有 instId，合约马丁停止必须带 instId：" + id);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("algoId", id);
        body.put("instId", instId);
        body.put("algoOrdType", MartingaleBotService.ALGO_TYPE_CONTRACT_DCA);

        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("algoId", id);
        metric.put("instId", instId);
        metric.put("state", bot.state());
        metric.put("side", bot.side());
        metric.put("paramsSnapshot", bot.paramsSnapshot());
        metric.put("request", body);

        List<JsonNode> data;
        try {
            data = tradeClient.stopDcaBot(body);
        } catch (RuntimeException ex) {
            actionLog.insert(HealthObjectKind.BOT, id, RULE_MANUAL, HealthAction.CLOSE_ALL,
                    "停止机器人被上游拒绝：" + ex.getMessage(), metric, operator(operator));
            throw ex;
        }
        metric.put("response", data);

        // 停成功就立刻关账：让健康度不再对一台已经不存在的机器人报 DCA_VANISHED。
        try {
            String reason = note == null || note.isBlank() ? "人工停止机器人" : "人工停止机器人：" + note.trim();
            dcaBotRepository.markClosed(id, reason, OffsetDateTime.now());
        } catch (RuntimeException ex) {
            log.warn("机器人已停止但本地关账失败（对账会补上）algoId={}：{}", id, ex.toString());
        }

        actionLog.insert(HealthObjectKind.BOT, id, RULE_MANUAL, HealthAction.CLOSE_ALL,
                reason("STOP_BOT", false, note), metric, operator(operator));
        log.info("人工停止马丁机器人 algoId={} instId={} 操作人={}", id, instId, operator(operator));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("algoId", id);
        out.put("instId", instId);
        out.put("request", body);
        out.put("data", data);
        return out;
    }

    // ------------------------------------------------------------------ 闸门

    /**
     * 这笔仓现在能不能被本工具平掉；能平返回 null，不能平返回原因。
     *
     * <p>顺序有意义：先判「有没有仓」，再判「是不是机器人的」，最后才是行情闸。</p>
     */
    String blockedReason(Position pos, boolean force) {
        if (pos == null) {
            return "该币当前没有真实持仓";
        }
        if (!(pos.contracts() > 0d)) {
            return "该币当前没有真实持仓";
        }
        if (pos.botAlgoId() != null && !pos.botAlgoId().isBlank()) {
            return "该仓属于马丁机器人 " + pos.botAlgoId()
                    + "，直接市价平掉会被它按层位继续买回来；请改用 POST /api/v1/strategy/health/bots/"
                    + pos.botAlgoId() + "/stop 停机器人（它会撤挂单并平掉剩余仓位）";
        }
        double floorPct = LIQ_FLOOR_MULTIPLE * pos.mmr() * Math.max(1d, pos.leverage()) * PERCENT;
        if (pos.liqPx() > 0d && pos.distToLiqPct() < floorPct) {
            return String.format(Locale.ROOT,
                    "距强平仅 %.2f%%，已低于 %.1f×保证金率×杠杆（%.2f%%）的底线：市价单的滑点会直接吃掉剩下的保证金，"
                            + "本工具不执行，请在交易所手工处理或让它自然强平。",
                    pos.distToLiqPct(), LIQ_FLOOR_MULTIPLE, floorPct);
        }
        if (force) {
            return null;
        }
        Double spread = coinProfileService.currentSpreadBps(pos.instId());
        if (spread == null) {
            // 没有盘口样本时不拦：这是人工紧急操作，数据缺失不该成为拦住处置的理由。
            return null;
        }
        CoinProfile profile = coinProfileService.latest(pos.instId()).orElse(null);
        Double med = profile == null ? null : profile.spreadBpsMed();
        Double p99 = profile == null ? null : profile.spreadBpsP99();
        if (med != null && p99 != null && med > 0d && p99 > 0d
                && spread > SPREAD_MULTIPLE * med && spread > p99) {
            return String.format(Locale.ROOT,
                    "当前点差 %.1f bps，超过中位 %.1f bps 的 %.0f 倍且高于 P99 %.1f bps：此刻市价平仓的滑点可能比止损本身还贵。"
                            + "确认要强行平仓请带 force=true（会在动作流水里记 forced=true）。",
                    spread, med, SPREAD_MULTIPLE, p99);
        }
        return null;
    }

    private Position resolve(String instId, String posSide) {
        if (instId == null || instId.isBlank()) {
            throw new BadRequestException("instId 不能为空");
        }
        String target = instId.trim().toUpperCase(Locale.ROOT);
        String side = posSide == null ? "" : posSide.trim().toLowerCase(Locale.ROOT);
        List<Position> matches = new ArrayList<>();
        for (Position pos : realPositions()) {
            if (!pos.instId().equals(target)) {
                continue;
            }
            if (side.isEmpty() || side.equals(pos.posSide())) {
                matches.add(pos);
            }
        }
        if (matches.isEmpty()) {
            throw new UnprocessableException("交易所没有该持仓（可能已经平掉，或凭证/接口暂时不可用）："
                    + target + (side.isEmpty() ? "" : " " + side));
        }
        if (matches.size() > 1) {
            throw new BadRequestException("该币有多个方向/模式的持仓，必须指定 posSide：" + target);
        }
        return withBot(matches.get(0), botOwnership());
    }

    // ------------------------------------------------------------------ 采集

    /** 交易所实时持仓；读不到就抛 422，绝不返回空表让人误以为「没有仓位所以安全」。 */
    List<Position> realPositions() {
        List<JsonNode> nodes;
        try {
            nodes = tradeClient.positions("SWAP");
        } catch (RuntimeException ex) {
            throw new UnprocessableException("读取交易所持仓失败，无法处置：" + ex.getMessage());
        }
        if (nodes == null) {
            return List.of();
        }
        List<Position> out = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (node == null) {
                continue;
            }
            String instId = text(node, "instId");
            double rawPos = num(node, "pos");
            double contracts = Math.abs(rawPos);
            if (instId.isEmpty() || !(contracts > 0d)) {
                continue;
            }
            String posSide = text(node, "posSide");
            boolean longSide = posSide.isEmpty() || "net".equals(posSide) ? rawPos > 0d : "long".equals(posSide);
            double markPx = num(node, "markPx");
            double liqPx = num(node, "liqPx");
            double notional = num(node, "notionalUsd");
            if (!(notional > 0d) && markPx > 0d) {
                notional = contracts * markPx;
            }
            double leverage = num(node, "lever");
            double margin = num(node, "margin");
            if (!(margin > 0d) && leverage > 0d && notional > 0d) {
                margin = notional / leverage;
            }
            double distToLiqPct = markPx > 0d && liqPx > 0d ? Math.abs(markPx - liqPx) / markPx * PERCENT
                    : Double.NaN;
            out.add(new Position(instId, posSide, longSide, text(node, "mgnMode"), contracts,
                    num(node, "avgPx"), markPx, liqPx, leverage, notional, margin, num(node, "upl"),
                    distToLiqPct, mmrOf(instId, contracts), null));
        }
        return out;
    }

    private double mmrOf(String instId, double contracts) {
        try {
            OptionalDouble mmr = positionTierService.mmrFor(instId, contracts);
            if (mmr != null && mmr.isPresent() && mmr.getAsDouble() > 0d) {
                return mmr.getAsDouble();
            }
        } catch (RuntimeException ex) {
            log.debug("分层保证金率查询失败，退回默认值 {}：{}", DEFAULT_MMR, ex.toString());
        }
        return DEFAULT_MMR;
    }

    /** 该币当前最严重的结论级别；没有记录时返回 UNKNOWN（而不是 OK——没查过不等于安全）。 */
    private String worstLevel(String instId) {
        String worst = HealthLevel.UNKNOWN;
        try {
            for (HealthStateRow state : stateRepository.forObject(HealthObjectKind.COIN, instId)) {
                if (HealthLevel.severity(state.level()) > HealthLevel.severity(worst)) {
                    worst = state.level();
                }
            }
        } catch (RuntimeException ex) {
            log.debug("读取 {} 的健康状态失败：{}", instId, ex.toString());
        }
        return worst;
    }

    /** 每币「值得动手」的规则名（CRITICAL 或 WARN），按严重程度倒序。 */
    private Map<String, List<String>> blockingRulesByInst() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        Map<String, List<HealthStateRow>> byInst = new LinkedHashMap<>();
        try {
            for (HealthStateRow state : stateRepository.findByKind(HealthObjectKind.COIN)) {
                if (HealthLevel.severity(state.level()) < HealthLevel.severity(HealthLevel.WARN)) {
                    continue;
                }
                byInst.computeIfAbsent(state.objectId(), k -> new ArrayList<>()).add(state);
            }
        } catch (RuntimeException ex) {
            log.debug("读取健康状态列表失败：{}", ex.toString());
            return out;
        }
        for (Map.Entry<String, List<HealthStateRow>> entry : byInst.entrySet()) {
            List<HealthStateRow> rows = new ArrayList<>(entry.getValue());
            rows.sort((a, b) -> Integer.compare(HealthLevel.severity(b.level()),
                    HealthLevel.severity(a.level())));
            List<String> rules = new ArrayList<>(rows.size());
            for (HealthStateRow row : rows) {
                rules.add(row.rule());
            }
            out.put(entry.getKey(), rules);
        }
        return out;
    }

    /** 该币的仓位是否属于某台活着的马丁机器人（key = instId|posSide）。 */
    private Map<String, String> botOwnership() {
        Map<String, String> out = new LinkedHashMap<>();
        List<DcaBotRow> bots;
        try {
            bots = dcaBotRepository.liveBots();
        } catch (RuntimeException ex) {
            log.debug("读取机器人账本失败，本轮不做归属判断：{}", ex.toString());
            return out;
        }
        if (bots == null) {
            return out;
        }
        for (DcaBotRow bot : bots) {
            if (bot == null || bot.instId() == null || !bot.holdsPosition()) {
                continue;
            }
            String side = bot.side() == null ? "" : bot.side().trim().toLowerCase(Locale.ROOT);
            out.put(bot.instId() + "|" + side, bot.algoId());
            // 机器人侧记的是方向（long/short），持仓侧在净模式下是 net，两边都要能命中。
            out.putIfAbsent(bot.instId() + "|net", bot.algoId());
        }
        return out;
    }

    private static Position withBot(Position pos, Map<String, String> botByKey) {
        String side = pos.posSide() == null ? "" : pos.posSide().toLowerCase(Locale.ROOT);
        String algoId = botByKey.get(pos.instId() + "|" + side);
        if (algoId == null) {
            algoId = botByKey.get(pos.instId() + "|" + (pos.longSide() ? "long" : "short"));
        }
        if (algoId == null) {
            return pos;
        }
        return new Position(pos.instId(), pos.posSide(), pos.longSide(), pos.mgnMode(), pos.contracts(),
                pos.avgPx(), pos.markPx(), pos.liqPx(), pos.leverage(), pos.notionalUsd(), pos.marginUsd(),
                pos.unrealizedPnlUsd(), pos.distToLiqPct(), pos.mmr(), algoId);
    }

    /** 账户持仓模式（long_short_mode / net_mode）；拿不到返回空串，调用方按「不传 posSide」处理。 */
    private String posMode() {
        try {
            Object account = accountService.summary().get("account");
            if (account instanceof Map<?, ?> map) {
                Object mode = map.get("posMode");
                return mode == null ? "" : mode.toString().trim();
            }
        } catch (RuntimeException ex) {
            log.debug("读取账户持仓模式失败，按净持仓处理：{}", ex.toString());
        }
        return "";
    }

    /** 动作流水里的规则名：优先用该币当前最严重的规则，让 G4 冷却能对上。 */
    private String ruleOf(String instId) {
        List<String> rules = blockingRulesByInst().get(instId);
        return rules == null || rules.isEmpty() ? RULE_MANUAL : rules.get(0);
    }

    private static String adviceOf(List<String> rules, String level) {
        if (rules == null || rules.isEmpty()) {
            return level == null ? "" : HealthAction.NOTIFY;
        }
        return HealthLevel.blocksTrading(level) ? HealthAction.CLOSE_ALL : HealthAction.REDUCE_HALF;
    }

    private static String reason(String mode, boolean forced, String note) {
        StringBuilder sb = new StringBuilder("人工平仓（模式 ").append(mode).append("）");
        if (forced) {
            sb.append("，强制绕过流动性闸");
        }
        if (note != null && !note.isBlank()) {
            sb.append("：").append(note.trim());
        }
        return sb.toString();
    }

    private static String operator(String operator) {
        return operator == null || operator.isBlank() ? OPERATOR_DEFAULT : operator.trim();
    }

    private static double round(double value) {
        if (!Double.isFinite(value)) {
            return 0d;
        }
        return Math.round(value * 10000d) / 10000d;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value == null || value.isNull() ? "" : value.asString("").trim();
    }

    private static double num(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value == null || value.isNull()) {
            return 0d;
        }
        if (value.isNumber()) {
            return value.asDouble();
        }
        String raw = value.asString("").trim();
        if (raw.isEmpty()) {
            return 0d;
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException ex) {
            return 0d;
        }
    }
}