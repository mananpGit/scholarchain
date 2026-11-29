Derived from a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1 (repository experiments/results/raw) by experiments/analysis/derive_emr_run.py; analysis code 100f0b846c85b34e64a5d3f5c218bb56c397af8e (HEAD 17550ca84e63e8f2d69b6df3e18205804204f5e2, dirty=false)

Rounds

| attempt | round | status | runtime_s | step_duration_s | input_records_recount | output_records_tables | stages | tasks | failed_stages | task_failures | shuffle_read_bytes | shuffle_write_bytes |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| a01 | round-1 | COMPLETE | 772 | 798 | 14801474 | 22226316 | 826 | 6041 | 0 | 0 | 17868179866 | 17395039076 |
| a01 | round-2 | COMPLETE | 643 | 664 | 13524941 | 7844806 | 4156 | 37498 | 0 | 0 | 42302556235 | 41962537402 |
| a01 | round-2-flagged | COMPLETE | 668 | 690 | 21369747 | 7844806 | 4236 | 37789 | 0 | 0 | 42363889390 | 42015528537 |
| a01 | round-3 | COMPLETE | 614 | 634 | 12140191 | 5137777 | 2475 | 39745 | 0 | 0 | 58972444265 | 58977172367 |
| a01 | round-4 | COMPLETE | 797 | 820 | 26571861 | 2811391 | 2271 | 11994 | 0 | 0 | 22114704109 | 21973649378 |

Steps

| name | state | duration_s | failure |
| --- | --- | --- | --- |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-inspect-yarn | COMPLETED | 4.1 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-inspect-defaults | COMPLETED | 2.1 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-check-jar | COMPLETED | 2.1 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-fetch-jar | COMPLETED | 2.2 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-check-lifetime-timer | COMPLETED | 2.2 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-round-1 | COMPLETED | 798 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-round-2 | COMPLETED | 664 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-round-2-flagged | COMPLETED | 690 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-round-3 | COMPLETED | 634 | n/a |
| a-emr-spark-min-capacity-dev-20261125T225339Z-d2d87a-a01-round-4 | COMPLETED | 820 | n/a |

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
| 2.03 | 0.048 | 0.076 | 0.044 | 2.2 | 4 | True |

Gaps: {'count': 2, 'by_kind': {'call_failed': 1, 'eventlogs_not_fetched': 1}}
