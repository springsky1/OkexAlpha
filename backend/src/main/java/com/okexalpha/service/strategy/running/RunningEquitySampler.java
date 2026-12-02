package com.okexalpha.service.strategy.running;

import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.okexalpha.domain.RunningEquityRecord;
import com.okexalpha.repository.RunningEquityRepository;

/**
 * 运行中订单权益曲线的采样任务。
 *
 * <p>为什么要单独一个定时任务：三类数据源（交易所持仓 / 官方马丁 / 影子策略）都是<b>瞬时读数</b>，
 * 谁都不存历史。曲线只能由我们自己按固定节奏采下来，采样密度直接决定曲线能看出什么粒度的问题。</p>
 *
 * <p>三条硬约束：</p>
 * <ol>
 *   <li><b>只追加</b>：同一 (item_kind, item_key, ts_ms) 撞键就 DO NOTHING。采样是观测，
 *       回改上一轮的读数等于伪造历史；</li>
 *   <li><b>单轮失败不致命</b>：取数/写库失败只 log.warn 并跳过本轮，下一轮 fixedDelay 还会再来；
 *       手动触发（{@link #sampleNow()}）同样不外抛，最坏结果只是没补上点；</li>
 *   <li><b>没有运行项就只做清理</b>：空仓时不写任何行，但保留期清理照常执行，避免旧点被无限保留。</li>
 * </ol>
 */
@Component
public class RunningEquitySampler {

    private static final Logger log = LoggerFactory.getLogger(RunningEquitySampler.class);

    /** 一轮最多采多少项（与列表接口上限一致，防止异常数据把一轮采样撑爆）。 */
    private static final int SAMPLE_LIMIT = 200;

    /** 保留期（天）：超过这个天数的采样点每轮顺手删掉。 */
    private int retainDays = 30;

    private final RunningOrderService runningOrderService;
    private final RunningEquityRepository runningEquityRepository;

    /**
     * 一轮采样的互斥锁：定时任务与手动同步可能撞在一起。
     *
     * <p>用 tryLock 而不是 lock —— 手动触发拿不到锁时直接放弃补点，绝不让 HTTP 请求排在定时采样后面等。</p>
     */
    final ReentrantLock tickLock = new ReentrantLock();

    public RunningEquitySampler(RunningOrderService runningOrderService,
            RunningEquityRepository runningEquityRepository,
            @Value("${okx.strategy.running-equity.retain-days:30}") int retainDays) {
        this.runningOrderService = runningOrderService;
        this.runningEquityRepository = runningEquityRepository;
        this.retainDays = retainDays <= 0 ? 30 : retainDays;
    }

    /**
     * 一轮采样的结果。
     *
     * @param written 实际写入的行数：&gt;0 补了几个点，0 没有可写的点（空仓 / 取数失败 / 写库失败），
     *                -1 另一轮采样正在进行、本轮什么都没做（此时 tsMs 为 0）
     * @param tsMs    本轮的采样时刻（同一轮的所有点共用），written=-1 时为 0
     */
    public record SampleTick(int written, long tsMs) {
    }

    /** 采样一轮：写当前运行中的每个项，再删掉超过保留期的点（定时任务入口）。 */
    @Scheduled(fixedDelayString = "${okx.strategy.running-equity.interval-ms:60000}", initialDelayString = "30000")
    public void sample() {
        sampleNow();
    }

    /**
     * 立刻采一轮（手动同步用），返回这一轮写了多少行。
     *
     * <p>与定时任务走完全相同的逻辑：只追加、失败只记日志、空仓只做清理。唯一区别是拿不到锁时立刻返回
     * {@code written = -1}，不排队也不抛异常 —— 调用方据此告诉用户「这次只重取了列表」。</p>
     */
    public SampleTick sampleNow() {
        if (!tickLock.tryLock()) {
            log.debug("running equity tick skipped: another tick is running");
            return new SampleTick(-1, 0L);
        }
        try {
            return tick();
        } finally {
            tickLock.unlock();
        }
    }

    /** 真正的一轮：调用方必须已经持有 {@link #tickLock}。 */
    private SampleTick tick() {
        long tsMs = System.currentTimeMillis();
        List<Map<String, Object>> items;
        try {
            items = runningOrderService.runningItems(RunningOrderService.KIND_ALL, SAMPLE_LIMIT);
        } catch (RuntimeException ex) {
            log.warn("running equity sample skipped: {}", ex.getMessage());
            purgeExpired(tsMs);
            return new SampleTick(0, tsMs);
        }
        if (items.isEmpty()) {
            // 空仓：不写行，但照常清理 —— 否则长期没有运行项时旧点会被无限保留。
            purgeExpired(tsMs);
            return new SampleTick(0, tsMs);
        }
        int written = 0;
        try {
            List<RunningEquityRecord> points = runningOrderService.toEquityRecords(items, tsMs);
            if (!points.isEmpty()) {
                written = runningEquityRepository.insertAll(points).length;
                log.debug("running equity sampled {} points at {}", points.size(), tsMs);
            }
        } catch (RuntimeException ex) {
            log.warn("running equity sample write failed: {}", ex.getMessage());
            written = 0;
        }
        purgeExpired(tsMs);
        return new SampleTick(written, tsMs);
    }

    /** 删除超过保留期的采样点。 */
    void purgeExpired(long nowMs) {
        long cutOffMs = retentionCutOff(nowMs, retainDays);
        try {
            int removed = runningEquityRepository.deleteOlderThan(cutOffMs);
            if (removed > 0) {
                log.info("running equity retention purged {} rows older than {}", removed, cutOffMs);
            }
        } catch (RuntimeException ex) {
            log.warn("running equity retention purge failed: {}", ex.getMessage());
        }
    }

    /** 保留期截止点：天数 <= 0 视为不清理（返回 Long.MIN_VALUE，DELETE 命中 0 行）。 */
    static long retentionCutOff(long nowMs, int days) {
        return days <= 0 ? Long.MIN_VALUE : nowMs - days * 86_400_000L;
    }
}
