package com.okexalpha.strategy.engine;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure OKX contract-DCA ladder preview used by the V2 workbench.
 *
 * <p>The first entry is deliberately represented as order index {@code 0}; safety-order
 * prices are anchored to that entry and use cumulative spacing. This keeps the preview
 * independent from the live trading adapter and makes the exchange assumptions visible.</p>
 */
public final class OkxMartingaleV2 {

    public static final String CALIBRATED = "CALIBRATED";
    public static final String UNCALIBRATED_SCENARIO = "UNCALIBRATED_SCENARIO";

    private OkxMartingaleV2() {
    }

    /** Inputs expressed in the same units shown by the OKX DCA configuration UI. */
    public record Spec(double firstEntryPrice, boolean longSide, double pxStepsPct,
            double pxStepsMult, int safetyOrderCount, double firstOrderQty,
            double volumeMultiplier, double lotSize, double minQty) {
        public Spec {
            requirePositive("firstEntryPrice", firstEntryPrice);
            requirePositive("pxStepsPct", pxStepsPct);
            requirePositive("pxStepsMult", pxStepsMult);
            if (safetyOrderCount < 0) {
                throw new IllegalArgumentException("safetyOrderCount must be >= 0");
            }
            requirePositive("firstOrderQty", firstOrderQty);
            requirePositive("volumeMultiplier", volumeMultiplier);
            requirePositive("lotSize", lotSize);
            requirePositive("minQty", minQty);
        }

        private static void requirePositive(String name, double value) {
            if (!Double.isFinite(value) || value <= 0d) {
                throw new IllegalArgumentException(name + " must be a finite number > 0");
            }
        }
    }

    public record Order(int index, boolean initial, double price, double quantity) {
    }

    public record Preview(List<Order> orders, int safetyOrderCount, String calibration,
            double totalQuantity, double furthestPrice) {
        public Preview {
            orders = List.copyOf(orders);
        }
    }

    public static Preview preview(Spec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("spec is required");
        }
        List<Order> orders = new ArrayList<>(spec.safetyOrderCount() + 1);
        double total = 0d;
        double cumulativeStep = 0d;
        orders.add(new Order(0, true, spec.firstEntryPrice(), lotQty(spec.firstOrderQty(), spec)));
        total += orders.get(0).quantity();
        double furthest = spec.firstEntryPrice();
        for (int index = 1; index <= spec.safetyOrderCount(); index++) {
            cumulativeStep += spec.pxStepsPct() / 100d * Math.pow(spec.pxStepsMult(), index - 1);
            double price = spec.longSide()
                    ? spec.firstEntryPrice() * (1d - cumulativeStep)
                    : spec.firstEntryPrice() * (1d + cumulativeStep);
            if (!(price > 0d) || !Double.isFinite(price)) {
                throw new IllegalArgumentException("ladder price must remain > 0");
            }
            double quantity = lotQty(spec.firstOrderQty() * Math.pow(spec.volumeMultiplier(), index), spec);
            orders.add(new Order(index, false, price, quantity));
            total += quantity;
            furthest = price;
        }
        String calibration = Math.abs(spec.pxStepsMult() - 1d) < 1e-9
                ? CALIBRATED : UNCALIBRATED_SCENARIO;
        return new Preview(orders, spec.safetyOrderCount(), calibration, total, furthest);
    }

    private static double lotQty(double raw, Spec spec) {
        double minimum = Math.max(spec.minQty(), spec.lotSize());
        double rounded = Math.ceil(raw / spec.lotSize() - 1e-9) * spec.lotSize();
        return clean(Math.max(minimum, rounded));
    }

    private static double clean(double value) {
        return Math.round(value * 1_000_000_000d) / 1_000_000_000d;
    }
}
