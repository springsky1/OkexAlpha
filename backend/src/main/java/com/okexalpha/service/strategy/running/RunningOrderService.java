package com.okexalpha.service.strategy.running;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.domain.RunningEquityRecord;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.repository.RunningEquityRepository;
import com.okexalpha.service.account.AccountService;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.strategy.health.HealthLevel;
import com.okexalpha.strategy.health.HealthObjectKind;
import com.okexalpha.strategy.health.HealthRule;
import com.okexalpha.strategy.health.HealthRules;

import tools.jackson.databind.JsonNode;

/**
 * 「运行中的订单」聚合：把两类互不相干的数据源折成同一张卡片列表。
 *
 * <p>两类数据源的区别决定了这个类的形状：</p>
 * <ol>
 *   <li><b>PERP</b>：交易所实时持仓（{@code /account/positions}），是唯一「钱真的在市场上」的一类。
 *       必须走实时接口而不是已平仓镜像表——镜像表存的是历史仓位，拿它当运行中会把平掉的仓当成活的；</li>
 *   <li><b>MARTINGALE</b>：官方合约马丁机器人。本地账本（{@code okx_dca_bot}）是主，官方 ongoing 是补：
 *       官方接口抖动时本地账本照常出卡片，只是 pnl 为 null —— 宁可显示「不知道」，
 *       也不能因为上游限流就让运行中的机器人从页面上消失；</li>
 * </ol>
 *
 * <p>影子策略<b>不在</b>这张表里：它不下真单、盈亏是本地算的模拟值，和真实持仓混排会让人把模拟收益
 * 读成账户收益。影子数据有完整的「影子订单」页（{@code /api/v1/strategy/shadow/*}），不需要在这里重复一份。
 * {@link #KIND_SHADOW} 只为兼容历史曲线（{@code okx_running_equity} 里的 SHADOW 行）和旧调用方保留。</p>
 *
 * <p>容错口径：任何一类内部异常只记 log.warn 并让该类返回空，其它类照常返回；
 * 降级原因进 {@code issues} 数组（前端按 kind 只给那一类显示提示），而不是把整页 500。</p>
 */
@Service
public class RunningOrderService {

    private static final Logger log = LoggerFactory.getLogger(RunningOrderService.class);

    public static final String KIND_ALL = "all";
    public static final String KIND_PERP = "perp";
    public static final String KIND_MARTINGALE = "martingale";
    public static final String KIND_SHADOW = "shadow";

    /** 明确可点的两类（shadow 是历史遗留 kind：列表恒为空，只服务于历史曲线查询）。 */
    private static final Set<String> KINDS = Set.of(KIND_PERP, KIND_MARTINGALE, KIND_SHADOW);

    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 200;
    private static final int DEFAULT_EQUITY_LIMIT = 500;
    /** 已平仓历史单页上限（OKX positions-history 上限 100）：永续「已实现」只在这个窗口内归集。 */
    private static final int CLOSED_HISTORY_LIMIT = 100;
    private static final int MAX_EQUITY_LIMIT = 2000;

    private final AccountService accountService;
    private final DcaBotRepository dcaBotRepository;
    private final MartingaleBotService martingaleBotService;
    private final RunningEquityRepository runningEquityRepository;
    /** 健康度跨轮状态：运行项那一行显示的风险快照就取这里，不重复跑规则、也不依赖体检是否刚跑过。 */
    private final HealthStateRepository healthStateRepository;

    public RunningOrderService(AccountService accountService, DcaBotRepository dcaBotRepository,
            MartingaleBotService martingaleBotService, RunningEquityRepository runningEquityRepository,
            HealthStateRepository healthStateRepository) {
        this.accountService = accountService;
        this.dcaBotRepository = dcaBotRepository;
        this.martingaleBotService = martingaleBotService;
        this.runningEquityRepository = runningEquityRepository;
        this.healthStateRepository = healthStateRepository;
    }

    // ------------------------------------------------------------------ 列表

    /**
     * 运行中订单列表（三类合并）。
     *
     * <p>影子策略（本地模拟盘）不在这个列表里：它不下真单、盈亏是自己算的，和交易所持仓/官方马丁
     * 混排会让人把模拟收益当真实收益读。影子数据走完整的「影子订单」页（/api/v1/strategy/shadow/*）。
     * 因此 kind=shadow 仍然可以被解析，但列表恒为空，只为兼容旧调用方与历史曲线。</p>
     *
     * @param kind  all / perp / martingale（默认 all；非法值抛 IllegalArgumentException → 400）
     * @param limit 条数上限，默认 100、上限 200
     */
    public Map<String, Object> running(String kind, Integer limit) {
        String resolved = resolveKind(kind, true);
        int size = clamp(limit, DEFAULT_LIMIT, MAX_LIMIT);

        List<Map<String, Object>> items = new ArrayList<>();
        List<Map<String, Object>> issues = new ArrayList<>();
        if (KIND_ALL.equals(resolved) || KIND_PERP.equals(resolved)) {
            collectPerp(items, issues, size);
        }
        if (KIND_ALL.equals(resolved) || KIND_MARTINGALE.equals(resolved)) {
            collectMartingale(items, issues, size);
        }
        List<Map<String, Object>> page = items.size() > size ? new ArrayList<>(items.subList(0, size)) : items;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", resolved);
        out.put("total", page.size());
        out.put("items", page);
        out.put("issues", issues);
        return out;
    }

    /** 采样器用的窄入口：只要卡片列表，不要 envelope。 */
    public List<Map<String, Object>> runningItems(String kind, int limit) {
        Object items = running(kind, limit).get("items");
        if (items instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>(list.size());
            for (Object row : list) {
                if (row instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> typed = (Map<String, Object>) map;
                    out.add(typed);
                }
            }
            return out;
        }
        return List.of();
    }

    // ------------------------------------------------------------------ PERP

    /**
     * 交易所实时持仓（SWAP）。
     *
     * <p>未配凭证 / 上游失败时 {@link AccountService#positions} 自己就是容错的（返回 ok=false 或空 items），
     * 这里只需要把降级原因翻成一条 issue。</p>
     */
    private void collectPerp(List<Map<String, Object>> items, List<Map<String, Object>> issues, int limit) {
        try {
            Map<String, Object> out = accountService.positions("SWAP");
            if (Boolean.FALSE.equals(out.get("configured"))) {
                issues.add(issue(KIND_PERP, text(out.get("notice"), "未配置完整凭证，交易所持仓不可用。")));
                return;
            }
            if (Boolean.FALSE.equals(out.get("ok"))) {
                issues.add(issue(KIND_PERP, errorMessage(out.get("error"), "交易所持仓查询失败。")));
                return;
            }
            List<Map<String, Object>> rows = asList(out.get("items"));
            // 实时持仓不带「已实现」（OKX /account/positions 本身就不给），要另外去已平仓历史里按 instId 归集。
            // 只在真的有持仓时才多打一次接口；拿不到就整列留 null，不影响其它列。
            List<Map<String, Object>> closed = rows.isEmpty() ? List.of() : closedPositions();
            for (Map<String, Object> row : rows) {
                if (items.size() >= limit) {
                    return;
                }
                items.add(perpItem(row, closed));
            }
        } catch (RuntimeException ex) {
            log.warn("running perp aggregation failed", ex);
            issues.add(issue(KIND_PERP, "交易所持仓查询失败：" + ex.getMessage()));
        }
    }

    private Map<String, Object> perpItem(Map<String, Object> row, List<Map<String, Object>> closed) {
        String instId = text(row.get("instId"), "");
        String posSide = text(row.get("posSide"), "net");
        String mgnMode = text(row.get("mgnMode"), "");
        Double margin = num(row.get("margin"));
        Double upl = num(row.get("upl"));
        // 交易所实时持仓若直接给了已实现就用它（个别品种会带），否则回落到已平仓历史归集。
        Double realized = num(row.get("realizedPnl"));
        if (realized == null) {
            realized = realizedOf(closed, instId, num(row.get("cTime")));
        }
        Double total = sumPnl(realized, upl);

        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("lever", row.get("lever"));
        extra.put("liqPx", row.get("liqPx"));
        extra.put("openAvgPx", row.get("avgPx"));
        extra.put("markPx", row.get("markPx"));
        extra.put("sz", row.get("pos"));
        extra.put("notionalUsd", row.get("notionalUsd"));
        extra.put("uplRatio", row.get("uplRatio"));

        Map<String, Object> item = baseItem(KIND_PERP, instId + "|" + posSide);
        item.put("title", instId);
        item.put("subtitle", (posSide + " " + mgnMode).trim());
        item.put("instId", instId);
        item.put("side", posSide);
        item.put("state", "OPEN");
        item.put("investedUsd", margin);
        // 交易所没给「已实现」时必须保持 null，不能补 0 —— 0 会让「已实现 + 浮动 = 合计」的等式骗人，
        // 也会让分组汇总把它当成真的 0 计进去。
        item.put("realizedPnlUsd", realized);
        item.put("unrealizedPnlUsd", upl);
        item.put("totalPnlUsd", total);
        item.put("equityUsd", equity(margin, total));
        item.put("returnPct", returnPct(margin, total));
        item.put("extra", extra);
        item.put("health", healthOf(HealthObjectKind.COIN, instId));
        return item;
    }

    // ------------------------------------------------------------------ MARTINGALE

    /**
     * 官方合约马丁机器人：本地账本为主，官方 ongoing 补 pnl。
     *
     * <p>两个方向都要覆盖：本地有官方没有（机器人刚被停/接口抖动）照样出卡片；
     * 官方有本地没有（网页手工建、或对账还没跑到）也要出现在列表里，否则用户会以为它凭空消失了。</p>
     */
    private void collectMartingale(List<Map<String, Object>> items, List<Map<String, Object>> issues, int limit) {
        List<DcaBotRow> locals;
        try {
            locals = dcaBotRepository.liveBots();
        } catch (RuntimeException ex) {
            log.warn("running martingale ledger read failed", ex);
            issues.add(issue(KIND_MARTINGALE, "本地马丁账本读取失败：" + ex.getMessage()));
            return;
        }

        Map<String, JsonNode> official = new LinkedHashMap<>();
        String officialError = null;
        try {
            for (JsonNode node : martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)) {
                String algoId = text(node, "algoId");
                if (algoId != null && !algoId.isBlank()) {
                    official.put(algoId, node);
                }
            }
        } catch (RuntimeException ex) {
            // 关键：官方挂了不能把整类清空 —— 本地账本里的机器人仍然是活的，只是 pnl 暂时未知。
            log.warn("official dca ongoing list failed, falling back to local ledger: {}", ex.getMessage());
            officialError = ex.getMessage();
            issues.add(issue(KIND_MARTINGALE, "官方机器人接口不可用，盈亏暂缺：" + officialError));
        }

        Set<String> seen = new LinkedHashSet<>();
        // 官方 ongoing 先出：本地账本里可能存着早就停掉的历史行，先让本地行占名额会把官方新机器人挤出列表。
        // 本地行的元数据（instId / 方向 / 状态 / 投入）仍然优先 —— 那是我们自己下注时记的原始值。
        Map<String, DcaBotRow> localById = new LinkedHashMap<>();
        for (DcaBotRow bot : locals) {
            localById.put(bot.algoId(), bot);
        }
        for (Map.Entry<String, JsonNode> entry : official.entrySet()) {
            if (items.size() >= limit) {
                return;
            }
            seen.add(entry.getKey());
            JsonNode node = entry.getValue();
            DcaBotRow local = localById.get(entry.getKey());
            items.add(martingaleItem(entry.getKey(),
                    local != null ? local.instId() : text(node, "instId"),
                    local != null ? local.side() : text(node, "direction"),
                    local != null ? local.state() : text(node, "state"),
                    local == null ? null : local.investmentUsd(),
                    node));
        }
        // 本地有、官方没有（机器人刚被停 / 接口抖动）照样出卡片，只是那一行的收益未知。
        for (DcaBotRow bot : locals) {
            if (items.size() >= limit) {
                return;
            }
            if (seen.contains(bot.algoId())) {
                continue;
            }
            items.add(martingaleItem(bot.algoId(), bot.instId(), bot.side(), bot.state(), bot.investmentUsd(),
                    null));
        }
    }

    private Map<String, Object> martingaleItem(String algoId, String instId, String side, String state,
            Double localInvestmentUsd, JsonNode official) {
        // 官方 investmentAmt 是「机器人总投入保证金」，本地没登记时用它兜底。
        Double officialInvestment = official == null ? null : num(official, "investmentAmt");
        Double investedUsd = localInvestmentUsd != null ? localInvestmentUsd : officialInvestment;
        // 官方 ongoing 的字段叫 totalPnl（历史上这里错读成 pnl，导致马丁每一行的收益恒为 null）。
        Double totalPnlUsd = official == null ? null : totalPnlOf(official);
        // 已实现拆不出来就用「合计 - 未实现」反推；官方持仓取不到时两列都留 null，绝不用 0 冒充。
        Double unrealizedPnlUsd = official == null ? null : unrealizedOf(algoId);
        Double realizedPnlUsd = totalPnlUsd == null || unrealizedPnlUsd == null
                ? null
                : totalPnlUsd - unrealizedPnlUsd;

        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("instId", instId);
        extra.put("algoOrdType", official == null ? null : text(official, "algoOrdType"));
        extra.put("createdTime", official == null ? null : joinNonBlank(text(official, "cTime"), text(official, "createdTime")));
        extra.put("pnlRatio", official == null ? null : text(official, "pnlRatio"));
        extra.put("totalFundingFee", official == null ? null : text(official, "totalFundingFee"));
        extra.put("official", official == null ? Boolean.FALSE : Boolean.TRUE);

        Map<String, Object> item = baseItem(KIND_MARTINGALE, algoId);
        // 本地账本 (okx_dca_bot) 没有 name 列，只能退到 algoId —— 官方智能体给的是「name 或 algoId」。
        item.put("title", algoId);
        item.put("subtitle", joinNonBlank(instId, side));
        item.put("instId", instId);
        item.put("side", side);
        item.put("state", state);
        item.put("investedUsd", investedUsd);
        item.put("realizedPnlUsd", realizedPnlUsd);
        item.put("unrealizedPnlUsd", unrealizedPnlUsd);
        item.put("totalPnlUsd", totalPnlUsd);
        item.put("equityUsd", equity(investedUsd, totalPnlUsd));
        item.put("returnPct", returnPct(investedUsd, totalPnlUsd));
        item.put("extra", extra);
        item.put("health", healthOf(HealthObjectKind.BOT, algoId));
        return item;
    }

    /**
     * 官方 ongoing 的合计收益：优先 {@code totalPnl}，缺失时用 {@code pnlRatio × investmentAmt} 兜底
     * （pnlRatio 是比率不是百分数，官方口径下 totalPnl ≈ pnlRatio × investmentAmt）。
     */
    private static Double totalPnlOf(JsonNode node) {
        Double pnl = num(node, "totalPnl");
        if (pnl != null) {
            return pnl;
        }
        Double ratio = num(node, "pnlRatio");
        Double invested = num(node, "investmentAmt");
        return ratio == null || invested == null ? null : ratio * invested;
    }

    /**
     * 官方合约马丁某一台机器人当前的未实现盈亏：持仓接口里各条腿的 {@code upl} 求和。
     *
     * <p>尽力而为：取不到就 null（界面显示未知），绝不因为一次持仓查询失败把整行收益带空 ——
     * 合计收益那一列是独立字段，不依赖它。</p>
     */
    private Double unrealizedOf(String algoId) {
        try {
            List<JsonNode> legs = martingaleBotService.positions(algoId);
            if (legs == null || legs.isEmpty()) {
                return null;
            }
            double sum = 0d;
            boolean any = false;
            for (JsonNode leg : legs) {
                Double upl = num(leg, "upl");
                if (upl != null) {
                    sum += upl;
                    any = true;
                }
            }
            return any ? sum : null;
        } catch (RuntimeException ex) {
            log.debug("official dca positions unavailable for {}: {}", algoId, ex.getMessage());
            return null;
        }
    }

// ------------------------------------------------------------------ 健康度

    /**
     * 某个运行项的健康度快照（只读 {@code okx_health_state}，不跑规则）。
     *
     * <p>三种数据状态必须区分开，这是这一列存在的全部意义：<b>有记录且健康</b>、
     * <b>有记录但不健康</b>、<b>根本没有记录</b>。把第三类显示成 OK 就是把「漏检」读成「没风险」——
     * 因此在没有记录时 {@code level} 给 {@code null} 并置 {@code covered=false}，
     * 由前端画成灰色的「未覆盖」，而不是绿色徽标。</p>
     *
     * <p>这里刻意不调用 {@link com.okexalpha.service.strategy.health.HealthRunService}：
     * 列表是高频只读接口，跑一轮体检会连交易所、写三张表；体检的结果本身已经落在状态表里，
     * 直接读它即可，代价是一次按对象查询。</p>
     */
    private Map<String, Object> healthOf(String objectKind, String objectId) {
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("objectKind", objectKind);
        health.put("objectId", objectId);
        List<HealthStateRow> states;
        try {
            states = healthStateRepository.forObject(objectKind, objectId);
        } catch (RuntimeException ex) {
            // 健康度是附加信息：查不出来不能让整行消失，也不能让整页 500。
            log.debug("health state unavailable for {} {}: {}", objectKind, objectId, ex.getMessage());
            states = null;
        }
        boolean covered = states != null && !states.isEmpty();
        String level = covered ? worstLevel(states) : null;
        health.put("covered", covered);
        health.put("level", level);
        health.put("prevLevel", previousLevel(states, level));
        health.put("ruleCount", covered ? states.size() : 0);
        // actionable 只表示「达到需要人看一眼的程度」，与是否阻断交易分开：阻断只看 CRITICAL。
        health.put("actionable", covered && HealthLevel.actionable(level));
        health.put("worstRule", worstRule(states, level));
        health.put("tags", tagsOf(states));
        health.put("rules", ruleViews(states));
        health.put("lastSeenAt", lastSeenAt(states));
        return health;
    }

    /** 最差级别；没有任何记录时为 {@code null}（不是 OK）。 */
    static String worstLevel(List<HealthStateRow> states) {
        if (states == null || states.isEmpty()) {
            return null;
        }
        String worst = HealthLevel.OK;
        for (HealthStateRow state : states) {
            worst = HealthLevel.max(worst, state.level());
        }
        return worst;
    }

    /** 「上一轮」级别：取最差规则那一行的 prevLevel，用于页面上标「刚刚恶化」。 */
    private static String previousLevel(List<HealthStateRow> states, String level) {
        if (states == null || states.isEmpty() || level == null) {
            return null;
        }
        for (HealthStateRow state : states) {
            if (level.equals(state.level())) {
                return state.prevLevel();
            }
        }
        return null;
    }

    /** 决定这个级别的那条规则（悬停时显示，回答「为什么是 WARN」）。 */
    private static String worstRule(List<HealthStateRow> states, String level) {
        if (states == null || states.isEmpty() || level == null) {
            return null;
        }
        for (HealthStateRow state : states) {
            if (level.equals(state.level())) {
                return state.rule();
            }
        }
        return null;
    }

    /** 行动级（WARN 及以上）规则的风险维度标签，去重保序。 */
    private static List<String> tagsOf(List<HealthStateRow> states) {
        Set<String> tags = new LinkedHashSet<>();
        if (states == null) {
            return new ArrayList<>(tags);
        }
        for (HealthStateRow state : states) {
            if (!HealthLevel.actionable(normalize(state.level()))) {
                continue;
            }
            HealthRule rule = HealthRules.find(state.rule());
            tags.add(rule == null ? "OTHER" : rule.tag());
        }
        return new ArrayList<>(tags);
    }

    /** 逐条规则视图，按严重度降序、同级按规则 id 排序（前端不再自己排）。 */
    private static List<Map<String, Object>> ruleViews(List<HealthStateRow> states) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (states == null) {
            return out;
        }
        List<HealthStateRow> sorted = new ArrayList<>(states);
        sorted.sort(Comparator
                .comparingInt((HealthStateRow row) -> -HealthLevel.severity(normalize(row.level())))
                .thenComparing(HealthStateRow::rule));
        for (HealthStateRow state : sorted) {
            HealthRule rule = HealthRules.find(state.rule());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rule", state.rule());
            row.put("title", rule == null ? state.rule() : rule.title());
            row.put("tag", rule == null ? "OTHER" : rule.tag());
            row.put("level", normalize(state.level()));
            row.put("prevLevel", state.prevLevel());
            row.put("blocking", rule != null && rule.blocking());
            row.put("pinned", state.pinned(Instant.now().toEpochMilli()));
            row.put("lastSeenAt", state.lastSeenAt());
            out.add(row);
        }
        return out;
    }

    /** 最近一次评估时刻（保留原始时间戳，前端自己格式化）。 */
    private static OffsetDateTime lastSeenAt(List<HealthStateRow> states) {
        OffsetDateTime latest = null;
        if (states == null) {
            return null;
        }
        for (HealthStateRow state : states) {
            OffsetDateTime ts = state.lastSeenAt();
            if (ts != null && (latest == null || ts.isAfter(latest))) {
                latest = ts;
            }
        }
        return latest;
    }

    /** 库里 level 是 text：空串按 OK 处理，避免一条空值把整个对象的级别拉成 null。 */
    private static String normalize(String level) {
        return level == null || level.isBlank() ? HealthLevel.OK : level;
    }

    // ------------------------------------------------------------------ 曲线

    /**
     * 某个运行项的权益曲线（按 tsMs 升序）。
     *
     * @param kind  perp / martingale / shadow（必填，不接受 all）
     * @param key   列表接口里返回的 key 原值
     * @param limit 点数上限，默认 500、上限 2000
     */
    public Map<String, Object> equity(String kind, String key, Integer limit) {
        String resolved = resolveKind(kind, false);
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key is required");
        }
        int size = clamp(limit, DEFAULT_EQUITY_LIMIT, MAX_EQUITY_LIMIT);
        String trimmed = key.trim();

        List<Map<String, Object>> points = new ArrayList<>();
        for (RunningEquityRecord row : runningEquityRepository.series(resolved.toUpperCase(Locale.ROOT), trimmed, size)) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("tsMs", row.tsMs());
            point.put("equityUsd", row.equityUsd());
            point.put("investedUsd", row.investedUsd());
            point.put("realizedPnlUsd", row.realizedPnlUsd());
            point.put("unrealizedPnlUsd", row.unrealizedPnlUsd());
            point.put("totalPnlUsd", row.totalPnlUsd());
            point.put("returnPct", row.returnPct());
            points.add(point);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", resolved);
        out.put("key", trimmed);
        out.put("total", points.size());
        out.put("points", points);
        return out;
    }

    /** 把一张卡片翻成采样行（采样器与测试共用同一套映射，避免两处口径不一致）。 */
    public List<RunningEquityRecord> toEquityRecords(List<Map<String, Object>> items, long tsMs) {
        List<RunningEquityRecord> out = new ArrayList<>(items == null ? 0 : items.size());
        if (items == null) {
            return out;
        }
        for (Map<String, Object> item : items) {
            String kind = text(item.get("kind"), "");
            String tableKind = switch (kind) {
                case KIND_PERP -> RunningEquityRecord.KIND_PERP;
                case KIND_MARTINGALE -> RunningEquityRecord.KIND_MARTINGALE;
                case KIND_SHADOW -> RunningEquityRecord.KIND_SHADOW;
                default -> null;
            };
            String key = text(item.get("key"), null);
            if (tableKind == null || key == null || key.isBlank()) {
                continue;
            }
            out.add(new RunningEquityRecord(tableKind, key, tsMs,
                    num(item.get("equityUsd")), num(item.get("investedUsd")), num(item.get("realizedPnlUsd")),
                    num(item.get("unrealizedPnlUsd")), num(item.get("totalPnlUsd")), num(item.get("returnPct"))));
        }
        return out;
    }

    // ------------------------------------------------------------------ 内部

    /**
     * kind 归一化。
     *
     * @param allowAll 列表接口允许 all；曲线接口必须指名某一类（all 没有单一曲线可画）
     */
    static String resolveKind(String kind, boolean allowAll) {
        String value = kind == null || kind.isBlank() ? null : kind.trim().toLowerCase(Locale.ROOT);
        if (value == null) {
            if (allowAll) {
                return KIND_ALL;
            }
            throw new IllegalArgumentException("kind is required (perp|martingale|shadow)");
        }
        if (allowAll && KIND_ALL.equals(value)) {
            return KIND_ALL;
        }
        if (KINDS.contains(value)) {
            return value;
        }
        throw new IllegalArgumentException(allowAll
                ? "kind must be one of all|perp|martingale|shadow"
                : "kind must be one of perp|martingale|shadow");
    }

    private static Map<String, Object> baseItem(String kind, String key) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("kind", kind);
        item.put("key", key);
        return item;
    }

    private static Map<String, Object> issue(String kind, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", kind);
        out.put("message", message == null ? "" : message);
        return out;
    }

    /** 权益 = 本金 + 合计盈亏；任一为 null 时整列为 null（不拿 0 冒充「刚好不赚不亏」）。 */
    static Double equity(Double investedUsd, Double totalPnlUsd) {
        return investedUsd == null || totalPnlUsd == null ? null : investedUsd + totalPnlUsd;
    }

    /** 收益率：本金必须为正才算，否则除零无意义 → null。 */
    static Double returnPct(Double investedUsd, Double totalPnlUsd) {
        return investedUsd == null || investedUsd <= 0d || totalPnlUsd == null
                ? null
                : totalPnlUsd / investedUsd * 100d;
    }

    /**
     * 合计盈亏 = 已实现 + 浮动。
     *
     * <p>任一端为 null 时不能当 0 加：只有一边知道就返回那一边（界面上另一边显示「—」，
     * 合计照样有意义），两边都不知道才返回 null。</p>
     */
    static Double sumPnl(Double realizedPnlUsd, Double unrealizedPnlUsd) {
        if (realizedPnlUsd == null) {
            return unrealizedPnlUsd;
        }
        return unrealizedPnlUsd == null ? realizedPnlUsd : realizedPnlUsd + unrealizedPnlUsd;
    }

    /**
     * 本仓已实现盈亏：把该合约在已平仓历史里、开仓时间之后平掉的 realizedPnl 求和。
     *
     * <p>为什么必须按开仓时间截断：已平仓历史是全账户的历史仓位，同一个 instId 可能有赚有亏的旧仓。
     * 不做时间截断就会把几个月前平掉的老仓盈亏挂到当前持仓上，数字看着正常、含义是错的。</p>
     *
     * <p>为什么只按 instId、不按 posSide：OKX 平仓历史里 posSide 与开仓方向未必一致（单向持仓下是 net），
     * 按 posSide 严格匹配会把同一合约的历史整体过滤掉，宁可多算也不要恒为 0。</p>
     *
     * @param openTimeMs 当前持仓的开仓时间（毫秒）；null 时退化为不做时间截断
     */
    static Double realizedOf(List<Map<String, Object>> closed, String instId, Double openTimeMs) {
        if (closed == null || closed.isEmpty() || instId == null || instId.isBlank()) {
            return null;
        }
        double sum = 0d;
        boolean any = false;
        for (Map<String, Object> row : closed) {
            if (!instId.equals(text(row.get("instId"), ""))) {
                continue;
            }
            Double closeTime = num(row.get("uTime"));
            if (openTimeMs != null && closeTime != null && closeTime < openTimeMs) {
                continue;
            }
            Double pnl = num(row.get("realizedPnl"));
            if (pnl == null) {
                continue;
            }
            sum += pnl;
            any = true;
        }
        return any ? sum : null;
    }

    /**
     * 已平仓历史（{@code /account/positions-history}）最近一页。
     *
     * <p>OKX 单页上限 100 条，所以「本仓已实现」只在这个窗口内归集 —— 已实现本来就是按平仓事件产生的，
     * 老仓位平完就离开当前仓的时间窗。取不到时返回空表，调用方按「未知」显示，不影响其它列。</p>
     */
    private List<Map<String, Object>> closedPositions() {
        try {
            Map<String, Object> out = accountService.positionsHistory("SWAP", CLOSED_HISTORY_LIMIT);
            if (out == null) {
                return List.of();
            }
            return asList(out.get("items"));
        } catch (RuntimeException ex) {
            log.debug("running perp closed history unavailable: {}", ex.getMessage());
            return List.of();
        }
    }

    private static int clamp(Integer limit, int fallback, int max) {
        int size = limit == null ? fallback : limit;
        return Math.min(Math.max(size, 1), max);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (Object row : list) {
            if (row instanceof Map<?, ?> map) {
                out.add((Map<String, Object>) map);
            }
        }
        return out;
    }

    private static List<String> instIdsOf(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object row : list) {
            if (row != null) {
                out.add(String.valueOf(row));
            }
        }
        return out;
    }

    private static String firstInstId(Object value) {
        List<String> ids = instIdsOf(value);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** 账户域的数字是字符串（OKX 原样返回），统一在这里转 double。 */
    static Double num(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            double d = number.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            double d = Double.parseDouble(text);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Double num(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            double d = value.asDouble();
            return Double.isFinite(d) ? d : null;
        }
        return num(value.asString());
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static String text(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? fallback : text;
    }

    private static String joinNonBlank(String left, String right) {
        String a = left == null ? "" : left.trim();
        String b = right == null ? "" : right.trim();
        if (a.isEmpty()) {
            return b;
        }
        return b.isEmpty() ? a : a + " " + b;
    }

    private static String errorMessage(Object error, String fallback) {
        if (error instanceof Map<?, ?> map) {
            Object message = map.get("message");
            if (message != null && !String.valueOf(message).isBlank()) {
                return String.valueOf(message);
            }
        }
        return fallback;
    }
}
