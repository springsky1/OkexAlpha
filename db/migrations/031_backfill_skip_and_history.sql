-- 031: 补拉作业区分「跳过（永久不可执行）」与真实失败，并收口历史取消/无效品种记录
--
-- 背景：2026-12-20 的全市场扫市最后 3 个 task 总是 PNUT/RVN/SOPH（OKX 51001 品种不存在），
-- 每轮重试 3 次后把整条 job 标 FAILED；取消作业又只改 job 状态，PENDING task 永远留在列表里。
-- 这里加两列：task_skipped（计数）与 warning（成功但带跳过的说明）。
-- 历史数据修复只做幂等 UPDATE：已取消作业的未结束任务 -> SKIPPED；仅因 51001/50030 失败且
-- 该 job 没有其它 FAILED 任务的 -> SKIPPED + job=DONE + warning。其它失败原样保留。

ALTER TABLE okx_backfill_job ADD COLUMN IF NOT EXISTS task_skipped integer NOT NULL DEFAULT 0;
ALTER TABLE okx_backfill_job ADD COLUMN IF NOT EXISTS warning text;

-- 已取消（终态）作业下遗留的 PENDING/RUNNING task 没有执行意义：统一收口为 SKIPPED。
UPDATE okx_backfill_task t
   SET status = 'SKIPPED', finished_at = coalesce(t.finished_at, now()), updated_at = now()
  FROM okx_backfill_job j
 WHERE t.job_id = j.id
   AND j.status = 'CANCELED'
   AND t.status IN ('PENDING', 'RUNNING');

-- 仅因「品种不存在/区间超出保留期」而失败的 job：任务改记 SKIPPED，job 改记 DONE，保留 warning。
WITH bad AS (
    SELECT t.job_id, t.id
      FROM okx_backfill_task t
      JOIN okx_backfill_job j ON j.id = t.job_id
     WHERE j.status = 'FAILED'
       AND t.status = 'FAILED'
       AND (t.last_error ILIKE '%okx error 51001:%' OR t.last_error ILIKE '%okx error 50030:%')
       AND NOT EXISTS (
           SELECT 1 FROM okx_backfill_task t2
            WHERE t2.job_id = t.job_id AND t2.status = 'FAILED'
              AND NOT (t2.last_error ILIKE '%okx error 51001:%' OR t2.last_error ILIKE '%okx error 50030:%')
       )
)
UPDATE okx_backfill_task t
   SET status = 'SKIPPED', finished_at = coalesce(t.finished_at, now()), updated_at = now()
  FROM bad
 WHERE t.id = bad.id;

WITH repaired AS (
    SELECT j.id
      FROM okx_backfill_job j
     WHERE j.status = 'FAILED'
       AND EXISTS (SELECT 1 FROM okx_backfill_task t WHERE t.job_id = j.id AND t.status = 'SKIPPED')
       AND NOT EXISTS (SELECT 1 FROM okx_backfill_task t WHERE t.job_id = j.id AND t.status = 'FAILED')
)
UPDATE okx_backfill_job j
   SET status = 'DONE',
       error = NULL,
       warning = coalesce(j.warning, '部分任务已跳过：上游品种不存在或超出保留期'),
       updated_at = now()
  FROM repaired r
 WHERE j.id = r.id;

-- 统一刷新计数（历史 job 的 task_failed 之前包含 51001 的 3 个失败）。
UPDATE okx_backfill_job j SET
    task_total = (SELECT count(*) FROM okx_backfill_task t WHERE t.job_id = j.id),
    task_done = (SELECT count(*) FROM okx_backfill_task t WHERE t.job_id = j.id AND t.status = 'DONE'),
    task_failed = (SELECT count(*) FROM okx_backfill_task t WHERE t.job_id = j.id AND t.status = 'FAILED'),
    task_skipped = (SELECT count(*) FROM okx_backfill_task t WHERE t.job_id = j.id AND t.status = 'SKIPPED'),
    rows_written = (SELECT coalesce(sum(t.rows_written), 0) FROM okx_backfill_task t WHERE t.job_id = j.id),
    updated_at = now()
 WHERE EXISTS (SELECT 1 FROM okx_backfill_task t WHERE t.job_id = j.id AND t.status = 'SKIPPED')
    OR j.task_skipped <> 0;

COMMENT ON COLUMN okx_backfill_job.task_skipped IS
    '跳过任务数：永久不可执行（品种不存在 51001 / 超出保留期 50030）或随作业取消而收口的任务';
COMMENT ON COLUMN okx_backfill_job.warning IS
    '作业成功但有跳过任务时的说明（例如部分品种已下架）；error 仍只表示真实失败';
