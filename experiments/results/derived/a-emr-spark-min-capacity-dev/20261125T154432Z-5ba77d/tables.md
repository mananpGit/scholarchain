Derived from a-emr-spark-min-capacity-dev/20261125T154432Z-5ba77d (repository experiments/results/raw) by experiments/analysis/derive_emr_run.py; analysis code 100f0b846c85b34e64a5d3f5c218bb56c397af8e (HEAD 17550ca84e63e8f2d69b6df3e18205804204f5e2, dirty=false)

Rounds

| attempt | round | status | runtime_s | step_duration_s | input_records_recount | output_records_tables | stages | tasks | failed_stages | task_failures | shuffle_read_bytes | shuffle_write_bytes |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |

Steps

| name | state | duration_s | failure |
| --- | --- | --- | --- |

Scaling

| event | value |
| --- | --- |
| first_container_pending_utc | n/a |
| task_start_mode | starts_at_0 |
| scale_out_request_s | n/a |
| scale_out_ready_s | n/a |
| holding_step | n/a |
| scale_in_request_s | n/a |
| scale_in_release_s | n/a |
| scale_out_observed | False |

Cost (ESTIMATE)

| instances_usd | ebs_usd | nat_usd | vpce_usd | total_usd | ceiling_usd | within_ceiling |
| --- | --- | --- | --- | --- | --- | --- |
| 0.222 | 0.005 | 0.008 | 0.014 | 0.25 | 4 | True |

Gaps: {'count': 1, 'by_kind': {'call_failed': 1}}
