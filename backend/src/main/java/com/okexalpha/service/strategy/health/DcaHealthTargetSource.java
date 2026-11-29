package com.okexalpha.service.strategy.health;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.strategy.health.HealthTargetSource;

/**
 * 把「本地仍认为是活的马丁机器人所在合约」纳入画像采集范围。
 *
 * <p>不接这个来源的话，一台只在马丁机器人里持有仓位、没有影子持仓的币永远没有画像，
 * 而画像缺失会让它的所有距离类规则退化成 UNKNOWN —— 等于这台机器人没人看着。
 * 也正因为如此，这里刻意读本地账本而不是官方列表：画像刷新不该依赖交易接口的可用性。</p>
 */
@Component
public class DcaHealthTargetSource implements HealthTargetSource {

    private static final Logger log = LoggerFactory.getLogger(DcaHealthTargetSource.class);

    private final DcaBotRepository repository;

    public DcaHealthTargetSource(DcaBotRepository repository) {
        this.repository = repository;
    }

    @Override
    public List<String> healthTargetInstIds() {
        Set<String> out = new LinkedHashSet<>();
        try {
            for (DcaBotRow bot : repository.liveBots()) {
                if (bot.instId() != null && !bot.instId().isBlank()) {
                    out.add(bot.instId());
                }
            }
        } catch (RuntimeException ex) {
            log.warn("读取马丁机器人账本失败（本轮画像候选集缺少机器人合约）：{}", ex.toString());
        }
        return new ArrayList<>(out);
    }
}