package com.okexalpha.web.dto;

import java.util.List;

/** 同步相关请求体。 */
public final class SyncRequests {

    private SyncRequests() {
    }

    public record InstrumentSyncRequest(List<String> instTypes, Boolean includeOptions, List<String> families) {
    }

    /** 仓位档位刷新：instFamilies 为空 = 刷新 okx_instrument 里全部在架永续的族。 */
    public record PositionTierRunRequest(List<String> instFamilies) {
    }

    public record BasicSyncRequest(
            List<String> instTypes,
            Boolean includeOptions,
            List<String> families,
            String instType,
            Integer maxInstruments,
            Integer maxCcys,
            List<String> bars,
            List<String> klineTypes,
            Integer days,
            Boolean includeFunding,
            Boolean includeRatios,
            List<String> ratioTypes) {
    }
}
