-- 013_runtime_setting：运行期可切换开关（页面手动切换，重启后保持）
--
-- 第一个使用者是「交易模式 mode」（SHADOW / DEMO / REAL）：
--   * yml 里的 okx.strategy.trading.mode 是默认值（重启/无覆盖时生效）；
--   * 页面开关把选择写进本表，重启后由 TradingModeService 启动时读回；
--   * 没有行 = 使用 yml 默认值（DELETE 即「恢复默认」）。
--
-- 通用键值表，后续运行期开关（如 trading.enabled 的暂停位）可复用，不另建表。

CREATE TABLE IF NOT EXISTS okx_runtime_setting (
    setting_key   text PRIMARY KEY,
    setting_value text NOT NULL,
    note          text,
    updated_by    text,
    updated_at    timestamptz NOT NULL DEFAULT now()
);
