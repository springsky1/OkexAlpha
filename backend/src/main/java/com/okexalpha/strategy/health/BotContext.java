package com.okexalpha.strategy.health;

import java.util.List;

import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;

/**
 * 单台马丁机器人本轮体检的输入快照。
 *
 * <p>把「账本里的建仓快照」与「交易所当前的实际情况」并列放在一起，是这一层的核心设计：
 * 参数漂移、仓位与机器人不对应、层位被止损截断这三类风险，都只能通过比较这两边才看得出来。
 * 只看其中一边，每一种都像是正常现象。</p>
 *
 * @param ledger                本地账本记录；null 表示这台机器人没有被登记（账本已关闭或漏登）
 * @param plan                  由建仓快照还原出的层位计划；null 表示参数不可用
 * @param currentPositions      交易所侧当前实际持仓（可能为空：机器人还在等信号）
 * @param subOrderFills         已成交加仓单的成交价（按层序），用于层位对齐检验
 * @param expectedInvestmentUsd 计划投入上限（首单 + 全部加仓层，美元）
 * @param accountEquityUsd      账户权益，用于预算占比
 * @param maxCoinBudgetFraction 该币允许占权益的比例上限（按流动性分层给）
 * @param stateStuck            true 表示当前状态停留时间已超过阈值
 * @param vanished              true 表示已连续从官方列表缺失超过告警阈值
 * @param paramsDrift           true 表示交易所侧参数与建仓快照不符（由对账层比对后告知，保持本层为纯函数）
 * @param paramsDriftDetail     漂移具体差在哪个字段，写进证据里方便人工核对
 * @param mmr                   该合约当前张数档位的维持保证金率（由上层查好传入，保持本层为纯函数）
 */
public record BotContext(DcaBotRow ledger, StressEngine.Plan plan, CoinProfile profile,
        List<Position> currentPositions, List<Double> subOrderFills, double expectedInvestmentUsd,
        double accountEquityUsd, double maxCoinBudgetFraction, boolean stateStuck, boolean vanished,
        boolean paramsDrift, String paramsDriftDetail, double feeTaker, double mmr, String dataQuality,
        double er4h, long nowMs) {

    /** 交易所侧的单个持仓事实。 */
    public record Position(String instId, boolean longSide, double avgPx, double markPx, double liqPx,
            double contracts, double notionalUsd, double leverage) {
    }

    public boolean hasLedger() {
        return ledger != null;
    }

    /** 已成交名义额合计（按当前真实持仓算，不是按计划上限）。 */
    public double filledNotionalUsd() {
        double sum = 0d;
        for (Position p : currentPositions) {
            sum += p.notionalUsd();
        }
        return sum;
    }

    public boolean holdsAnyPosition() {
        return !currentPositions.isEmpty();
    }

    public String instId() {
        if (ledger != null && ledger.instId() != null) {
            return ledger.instId();
        }
        return plan == null ? null : plan.instId();
    }

    /** 维持保证金率查询：全层位统一用本轮查到的档位值，避免纯函数层再依赖仓库。 */
    public StressEngine.MmrLookup mmrLookup() {
        double value = mmr > 0d && Double.isFinite(mmr) ? mmr : StressEngine.DEFAULT_MMR;
        return (instId, contracts) -> value;
    }

    public String algoId() {
        return ledger == null ? null : ledger.algoId();
    }
}
