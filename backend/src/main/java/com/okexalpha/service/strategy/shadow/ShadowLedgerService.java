package com.okexalpha.service.strategy.shadow;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.okexalpha.domain.PortfolioSnapshotRow;
import com.okexalpha.domain.ShadowAccountRow;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.repository.ShadowRepository;

/**
 * 影子单账户账本：保证金锁定/释放、手续费、资金费、已实现盈亏、冷却与权益快照。
 *
 * <p>恒等式：cash = initial + realized - margin_used - open_entry_fee；
 * equity = cash + margin_used + unrealized；available = cash。</p>
 */
@Service
public class ShadowLedgerService {

    private final ShadowRepository repository;

    @Value("${okx.strategy.shadow.initial-capital-usd:1000}")
    private double initialCapitalUsd = 1000d;

    @Value("${okx.strategy.shadow.manual-close-cooldown-minutes:60}")
    private long manualCloseCooldownMinutes = 60L;

    @Value("${okx.strategy.shadow.snapshot-interval-ms:60000}")
    private long snapshotIntervalMs = 60000L;

    public ShadowLedgerService(ShadowRepository repository) {
        this.repository = repository;
    }

    public double initialCapitalUsd() {
        return initialCapitalUsd;
    }

    public long manualCloseCooldownMinutes() {
        return manualCloseCooldownMinutes;
    }

    public long snapshotIntervalMs() {
        return snapshotIntervalMs;
    }

    public static class InsufficientCashException extends RuntimeException {
        private final double requiredUsd;
        private final double availableUsd;

        public InsufficientCashException(double requiredUsd, double availableUsd) {
            super(String.format(Locale.ROOT, "影子账户可用资金不足：需要 %.2f USD，可用 %.2f USD", requiredUsd, availableUsd));
            this.requiredUsd = requiredUsd;
            this.availableUsd = availableUsd;
        }

        public double requiredUsd() { return requiredUsd; }
        public double availableUsd() { return availableUsd; }
    }

    public record OpenCommand(Long strategyId, String instId, String positionSide, String orderSide, double sz,
            double entryPx, double markPx, double notionalUsd, double leverage, double liqPx, double marginUsd,
            double entryFee, String paramFingerprint, String ownerKey, String reason, String action,
            String clientOrderId) {}

    public record OpenResult(long positionId, long orderId, double entryFee, double cashAfter) {}

    public record AddCommand(long tradeId, Long strategyId, String instId, String orderSide, double sz,
            double entryPx, double markPx, double unrealizedPnl, double notionalUsd, double marginUsd, double liqPx,
            int layersCount, double addNotionalUsd, double addFee, double newFeeTotal) {}

    public record AddResult(long orderId, double fee, double cashAfter) {}

    public record CloseCommand(long tradeId, Long strategyId, String instId, String orderSide, double sz,
            double exitPx, double markPx, double exitNotionalUsd, double grossPnlUsd, double exitFeeUsd,
            double fundingUsd, double marginUsd, double entryFeeTotal, String reason, boolean liquidated,
            OffsetDateTime reentryBlockedUntil) {}

    public record CloseResult(long orderId, double exitPx, double grossPnlUsd, double exitFeeUsd, double fundingUsd,
            double realizedPnlUsd, OffsetDateTime reentryBlockedUntil) {}

    public record EquityPoint(long tsMs, double equityUsd, double availableUsd, double cashUsd, double marginUsedUsd,
            double unrealizedPnlUsd, double realizedPnlUsd, double feesUsd, double fundingUsd, double grossNotionalUsd,
            int positionCount, double initialCapitalUsd) {}

    /** 账户行不存在时按配置初始资金创建并写 INITIAL 流水。 */
    @Transactional
    public synchronized ShadowAccountRow ensureAccount() {
        ShadowAccountRow account = repository.findAccount();
        if (account != null) {
            return account;
        }
        long now = System.currentTimeMillis();
        repository.insertAccount(initialCapitalUsd, now);
        repository.insertCashLedger(now, "INITIAL", initialCapitalUsd, initialCapitalUsd, null, null,
                "影子账户初始资金");
        return repository.findAccount();
    }

    @Transactional
    public OpenResult open(OpenCommand cmd) {
        ensureAccount();
        ShadowAccountRow account = repository.lockAccount();
        if (cmd.clientOrderId() != null && !cmd.clientOrderId().isBlank()) {
            var existing = repository.findOrderByClientId(cmd.clientOrderId());
            if (existing != null) {
                long tradeId = existing.tradeId() == null ? 0L : existing.tradeId();
                return new OpenResult(tradeId, existing.id(), existing.feeUsd() == null ? 0d : existing.feeUsd(),
                        account.cashUsd());
            }
        }
        double need = cmd.marginUsd() + cmd.entryFee();
        if (account.cashUsd() + 1e-9 < need) {
            throw new InsufficientCashException(need, account.cashUsd());
        }
        long ts = System.currentTimeMillis();
        long positionId = repository.insertPosition(cmd.strategyId(), cmd.instId(), cmd.positionSide(), cmd.sz(),
                cmd.entryPx(), cmd.markPx(), cmd.notionalUsd(), 0d, cmd.leverage(), cmd.liqPx(), cmd.marginUsd(),
                cmd.paramFingerprint(), cmd.ownerKey(), cmd.entryFee());
        long orderId = repository.insertOrderFull(cmd.strategyId(), cmd.instId(), cmd.orderSide(), "market", cmd.sz(),
                cmd.entryPx(), cmd.notionalUsd(), "FILLED", cmd.reason(), ts, positionId,
                cmd.action() == null ? "OPEN" : cmd.action(), "SHADOW", cmd.entryFee(), 0d, 0d, 0d,
                cmd.clientOrderId());
        double afterMargin = account.cashUsd() - cmd.marginUsd();
        repository.insertCashLedger(ts, "MARGIN_LOCK", -cmd.marginUsd(), afterMargin, positionId, orderId,
                "开仓锁定保证金 " + cmd.instId());
        double cashAfter = afterMargin - cmd.entryFee();
        repository.insertCashLedger(ts, "FEE", -cmd.entryFee(), cashAfter, positionId, orderId,
                "开仓手续费 " + cmd.instId());
        repository.updateAccount(cashAfter, account.realizedPnlUsd(), account.feesUsd() + cmd.entryFee(),
                account.fundingUsd());
        return new OpenResult(positionId, orderId, cmd.entryFee(), cashAfter);
    }

    @Transactional
    public AddResult add(AddCommand cmd) {
        ensureAccount();
        ShadowAccountRow account = repository.lockAccount();
        double need = cmd.marginUsd() + cmd.addFee();
        if (account.cashUsd() + 1e-9 < need) {
            throw new InsufficientCashException(need, account.cashUsd());
        }
        long ts = System.currentTimeMillis();
        long orderId = repository.insertOrderFull(cmd.strategyId(), cmd.instId(), cmd.orderSide(), "market", cmd.sz(),
                cmd.entryPx(), cmd.addNotionalUsd(), "FILLED", "LAYER", ts, cmd.tradeId(), "ADD", "SHADOW",
                cmd.addFee(), 0d, 0d, 0d, null);
        repository.updatePositionAfterLayer(cmd.tradeId(), cmd.sz(), cmd.entryPx(), cmd.markPx(), cmd.unrealizedPnl(),
                cmd.notionalUsd(), cmd.marginUsd(), cmd.liqPx(), cmd.layersCount(), cmd.newFeeTotal());
        double afterMargin = account.cashUsd() - cmd.marginUsd();
        repository.insertCashLedger(ts, "MARGIN_LOCK", -cmd.marginUsd(), afterMargin, cmd.tradeId(), orderId,
                "加仓锁定保证金 " + cmd.instId());
        double cashAfter = afterMargin - cmd.addFee();
        repository.insertCashLedger(ts, "FEE", -cmd.addFee(), cashAfter, cmd.tradeId(), orderId,
                "加仓手续费 " + cmd.instId());
        repository.updateAccount(cashAfter, account.realizedPnlUsd(), account.feesUsd() + cmd.addFee(),
                account.fundingUsd());
        return new AddResult(orderId, cmd.addFee(), cashAfter);
    }

    @Transactional
    public CloseResult close(CloseCommand cmd) {
        ensureAccount();
        ShadowAccountRow account = repository.lockAccount();
        long ts = System.currentTimeMillis();
        double normal = cmd.grossPnlUsd() - cmd.entryFeeTotal() - cmd.exitFeeUsd() - cmd.fundingUsd();
        double realized = cmd.liquidated()
                ? Math.max(-cmd.marginUsd() - cmd.entryFeeTotal(), normal)
                : normal;
        // 让四笔平仓流水之和严格等于现金净变化：margin + entryFeeTotal + realized
        double grossForLedger = realized + cmd.entryFeeTotal() + cmd.exitFeeUsd() + cmd.fundingUsd();
        long orderId = repository.insertOrderFull(cmd.strategyId(), cmd.instId(), cmd.orderSide(), "market", cmd.sz(),
                cmd.exitPx(), cmd.exitNotionalUsd(), "FILLED", cmd.reason(), ts, cmd.tradeId(), "CLOSE", "SHADOW",
                cmd.exitFeeUsd(), cmd.fundingUsd(), cmd.grossPnlUsd(), realized, null);
        double b1 = account.cashUsd() + cmd.marginUsd();
        repository.insertCashLedger(ts, "MARGIN_RELEASE", cmd.marginUsd(), b1, cmd.tradeId(), orderId,
                "平仓释放保证金 " + cmd.instId());
        double b2 = b1 - cmd.exitFeeUsd();
        repository.insertCashLedger(ts, "FEE", -cmd.exitFeeUsd(), b2, cmd.tradeId(), orderId,
                "平仓手续费 " + cmd.instId());
        double b3 = b2 - cmd.fundingUsd();
        repository.insertCashLedger(ts, "FUNDING", -cmd.fundingUsd(), b3, cmd.tradeId(), orderId,
                "资金费 " + cmd.instId());
        double cashAfter = b3 + grossForLedger;
        repository.insertCashLedger(ts, "REALIZED_PNL", grossForLedger, cashAfter, cmd.tradeId(), orderId,
                "平仓盈亏结算 " + cmd.reason());
        double totalFee = cmd.entryFeeTotal() + cmd.exitFeeUsd();
        repository.closePositionFull(cmd.tradeId(), cmd.exitPx(), cmd.markPx(), cmd.grossPnlUsd(), totalFee,
                cmd.fundingUsd(), realized, cmd.reason(), cmd.reentryBlockedUntil());
        repository.updateAccount(cashAfter, account.realizedPnlUsd() + realized, account.feesUsd() + cmd.exitFeeUsd(),
                account.fundingUsd() + cmd.fundingUsd());
        return new CloseResult(orderId, cmd.exitPx(), cmd.grossPnlUsd(), cmd.exitFeeUsd(), cmd.fundingUsd(),
                realized, cmd.reentryBlockedUntil());
    }

    public int resumeReentry(String instId) {
        return repository.clearReentryBlocks(instId);
    }

    public boolean reentryBlocked(String instId) {
        OffsetDateTime until = repository.reentryBlockedUntil(instId);
        return until != null && until.isAfter(OffsetDateTime.now(ZoneOffset.UTC));
    }

    /** 写组合权益快照；force=false 时按 snapshotIntervalMs 节流。 */
    public synchronized boolean recordSnapshot(boolean force) {
        ShadowAccountRow account = ensureAccount();
        long now = System.currentTimeMillis();
        if (!force) {
            PortfolioSnapshotRow last = repository.latestPortfolio();
            if (last != null && now - last.tsMs() < snapshotIntervalMs) {
                return false;
            }
        }
        List<ShadowPositionRow> open = repository.openPositions();
        double margin = 0, gross = 0, net = 0, unrealized = 0, openFee = 0;
        for (ShadowPositionRow p : open) {
            double n = p.notionalUsd() == null ? 0d : p.notionalUsd();
            margin += p.marginUsd() == null ? 0d : p.marginUsd();
            gross += n;
            net += "long".equalsIgnoreCase(p.side()) ? n : -n;
            unrealized += p.unrealizedPnl() == null ? 0d : p.unrealizedPnl();
            openFee += p.feeUsd() == null ? 0d : p.feeUsd();
        }
        double equity = account.initialCapitalUsd() + account.realizedPnlUsd() + unrealized - openFee;
        String detail = String.format(Locale.ROOT,
                "{\"epoch\":%d,\"marginRatio\":%.6f,\"initialCapitalUsd\":%.4f,\"realizedPnlUsd\":%.4f,"
                        + "\"feesUsd\":%.4f,\"fundingUsd\":%.4f,\"openEntryFeeUsd\":%.4f}",
                account.epoch(), equity > 0 ? margin / equity : 0d, account.initialCapitalUsd(),
                account.realizedPnlUsd(), account.feesUsd(), account.fundingUsd(), openFee);
        repository.insertPortfolioFull(now, equity, account.cashUsd(), open.size(), gross, net, unrealized, detail,
                account.initialCapitalUsd(), account.cashUsd(), margin, account.realizedPnlUsd(),
                account.feesUsd(), account.fundingUsd(), openFee);
        return true;
    }

    /** 权益曲线：取 [fromMs, toMs] 的快照并按 maxPoints 等宽分桶（每桶保留最后一个点）。 */
    public List<EquityPoint> curve(long fromMs, long toMs, int maxPoints) {
        List<PortfolioSnapshotRow> rows = repository.portfolioRange(fromMs, toMs);
        List<EquityPoint> all = new ArrayList<>();
        for (PortfolioSnapshotRow r : rows) {
            if (r.equityUsd() == null) continue;
            double initial = r.initialCapitalUsd() == null ? initialCapitalUsd : r.initialCapitalUsd();
            all.add(new EquityPoint(r.tsMs(), r.equityUsd(), r.availableUsd() == null ? 0d : r.availableUsd(),
                    r.cashUsd() == null ? 0d : r.cashUsd(), r.marginUsedUsd() == null ? 0d : r.marginUsedUsd(),
                    r.unrealizedPnlUsd() == null ? 0d : r.unrealizedPnlUsd(),
                    r.realizedPnlUsd() == null ? 0d : r.realizedPnlUsd(),
                    r.feesUsd() == null ? 0d : r.feesUsd(), r.fundingUsd() == null ? 0d : r.fundingUsd(),
                    r.grossNotionalUsd() == null ? 0d : r.grossNotionalUsd(),
                    r.positionCount() == null ? 0 : r.positionCount(), initial));
        }
        int cap = Math.max(2, maxPoints);
        if (all.size() <= cap) return all;
        long span = Math.max(1L, toMs - fromMs);
        double bucketWidth = (double) span / cap;
        List<EquityPoint> out = new ArrayList<>();
        int lastBucket = -1;
        for (EquityPoint p : all) {
            int bucket = (int) Math.min(cap - 1, Math.max(0, Math.floor((p.tsMs() - fromMs) / bucketWidth)));
            if (bucket == lastBucket && !out.isEmpty()) {
                out.set(out.size() - 1, p);
            } else {
                out.add(p);
                lastBucket = bucket;
            }
        }
        return out;
    }
}
