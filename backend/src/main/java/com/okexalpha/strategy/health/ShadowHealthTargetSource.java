package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.repository.ShadowRepository;

/**
 * 需要画像的币之一：当前有未平仓影子持仓的币。
 *
 * <p>为什么以持仓为入口而不是「所有 SWAP」：一个币只有在真正有仓位时才有强平价、
 * 止损价、加仓层位这些要体检的东西。给 300 个没有仓位的币算画像，除了把限流吃满，
 * 只会让真正需要体检的币排队。</p>
 */
@Component
public class ShadowHealthTargetSource implements HealthTargetSource {

    private final ShadowRepository shadowRepository;

    public ShadowHealthTargetSource(ShadowRepository shadowRepository) {
        this.shadowRepository = shadowRepository;
    }

    @Override
    public List<String> healthTargetInstIds() {
        Set<String> out = new LinkedHashSet<>();
        for (ShadowPositionRow pos : shadowRepository.openPositions()) {
            if (pos.instId() != null && !pos.instId().isBlank()) {
                out.add(pos.instId());
            }
        }
        return new ArrayList<>(out);
    }
}