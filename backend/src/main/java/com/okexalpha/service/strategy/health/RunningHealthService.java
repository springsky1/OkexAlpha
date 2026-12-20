package com.okexalpha.service.strategy.health;

import com.okexalpha.service.strategy.running.RunningOrderService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 运行中持仓健康度聚合：只暴露当前活跃的永续持仓与马丁机器人，
 * 复用 /account/running 的实时快照（其中 health 块来自 V3 体检结果），
 * 并附带可执行的处置动作描述；真正的确认口令与风控闸门仍在 PositionDisposalService。
 */
@Service
public class RunningHealthService {

    public static final String CONFIRM_CLOSE = "CONFIRM-CLOSE-POSITION";
    public static final String CONFIRM_STOP_BOT = "CONFIRM-STOP-BOT";
    private static final int MAX_LIMIT = 500;

    private final RunningOrderService runningOrderService;
    private final HealthQueryService queryService;

    public RunningHealthService(RunningOrderService runningOrderService, HealthQueryService queryService) {
        this.runningOrderService = runningOrderService;
        this.queryService = queryService;
    }

    /** 当前活跃持仓/机器人的健康度列表；kind=perp|martingale|all，默认 all。 */
    public Map<String, Object> running(String kind, int limit) {
        String k = normalizeKind(kind);
        int size = Math.max(1, Math.min(limit, MAX_LIMIT));
        List<Map<String, Object>> raw = runningOrderService.runningItems(k, size);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : raw) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            item.put("actions", actionsFor(row));
            items.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", items.size());
        body.put("kind", k);
        body.put("generatedAt", Instant.now().toString());
        body.put("note", "健康级别来自最近一轮体检快照，请结合 ageMs/stale 判断新鲜度；终止动作需二次确认。");
        return body;
    }

    /** 单个运行项的健康详情：实时行 + 完整规则视图 + 收益曲线。 */
    public Map<String, Object> detail(String kind, String key) {
        String k = normalizeKind(kind);
        if (!RunningOrderService.KIND_PERP.equals(k) && !RunningOrderService.KIND_MARTINGALE.equals(k)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "kind 必须是 perp 或 martingale");
        }
        if (key == null || key.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "key 不能为空");
        }
        Map<String, Object> found = null;
        for (Map<String, Object> row : runningOrderService.runningItems(k, MAX_LIMIT)) {
            if (key.equals(String.valueOf(row.get("key")))) {
                found = row;
                break;
            }
        }
        if (found == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前没有该活跃持仓或机器人：" + key);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> item = new LinkedHashMap<>(found);
        item.put("actions", actionsFor(found));
        body.put("item", item);
        body.put("health", found.get("health"));
        body.put("actions", item.get("actions"));
        if (RunningOrderService.KIND_PERP.equals(k)) {
            String instId = String.valueOf(found.get("instId"));
            body.put("view", queryService.coin(instId));
            body.put("equity", runningOrderService.equity("perp", key, 240));
        } else {
            body.put("view", queryService.bot(key));
            body.put("equity", runningOrderService.equity("martingale", key, 240));
        }
        body.put("generatedAt", Instant.now().toString());
        return body;
    }

    private List<Map<String, Object>> actionsFor(Map<String, Object> row) {
        List<Map<String, Object>> out = new ArrayList<>();
        String kind = String.valueOf(row.get("kind"));
        if (RunningOrderService.KIND_PERP.equals(kind)) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("type", "close-position");
            a.put("label", "终止订单（市价平仓）");
            a.put("enabled", true);
            a.put("confirm", CONFIRM_CLOSE);
            a.put("instId", row.get("instId"));
            a.put("posSide", row.get("side"));
            a.put("note", "需要二次确认；强平底线不可绕过，流动性闸门命中时需 force 且仍受底线限制。");
            out.add(a);
        } else if (RunningOrderService.KIND_MARTINGALE.equals(kind)) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("type", "stop-bot");
            a.put("label", "停止机器人");
            a.put("enabled", true);
            a.put("confirm", CONFIRM_STOP_BOT);
            a.put("algoId", row.get("key"));
            a.put("note", "停止机器人会撤掉全部加仓单并按市价卖出剩余仓位，需要二次确认。");
            out.add(a);
        }
        return out;
    }

    private static String normalizeKind(String kind) {
        String k = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        if (k.isEmpty() || RunningOrderService.KIND_ALL.equals(k)) {
            return RunningOrderService.KIND_ALL;
        }
        if (RunningOrderService.KIND_PERP.equals(k) || RunningOrderService.KIND_MARTINGALE.equals(k)) {
            return k;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "kind 必须是 perp、martingale 或 all");
    }
}
