Derived from d1-query-load-1task-dev/20261126T141634Z-da4249 (repository experiments/results/raw) by experiments/analysis/derive_query_load.py; analysis code 100f0b846c85b34e64a5d3f5c218bb56c397af8e (HEAD 17550ca84e63e8f2d69b6df3e18205804204f5e2, dirty=false)

| concurrency | status | attempts | throttled_fraction | admitted | answered | error_rate | admitted_rps | p50_ms | p95_ms | p99_ms | p99_estimable | ecs_running_max | ecs_cpu_max | dynamodb_throttle_events |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | ran | 15 | 0 | 15 | 15 | 0 | 0.0975 | 9419 | 15898 | 15898 | False | 1 | 1.48 | n/a |
| 4 | ran | 15 | 0 | 15 | 15 | 0 | 0.435 | 9513 | 13581 | 13581 | False | 1 | 3.51 | n/a |
| 16 | ran | 16 | 0.0625 | 15 | 15 | 0 | 7.51 | 26186 | 43128 | 43128 | False | 1 | 5.3 | n/a |
| 64 | ran | 24 | 0.375 | 15 | 15 | 0 | 13.3 | 19968 | 43048 | 43048 | False | 1 | 2.78 | n/a |

Per-stage latency (answered requests)

| concurrency | stage | n | p50_ms | p95_ms | max_ms |
| --- | --- | --- | --- | --- | --- |
| 1 | plan | 15 | 5397 | 10449 | 10449 |
| 1 | resolve | 13 | 0 | 0 | 0 |
| 1 | retrieve | 13 | 191 | 1601 | 1601 |
| 1 | bundle | 13 | 0 | 1 | 1 |
| 1 | synthesize | 13 | 2979 | 4892 | 4892 |
| 1 | verify | 13 | 2 | 13 | 13 |
| 4 | plan | 15 | 5701 | 9522 | 9522 |
| 4 | resolve | 15 | 0 | 0 | 0 |
| 4 | retrieve | 15 | 145 | 426 | 426 |
| 4 | bundle | 15 | 0 | 1 | 1 |
| 4 | synthesize | 15 | 2990 | 6580 | 6580 |
| 4 | verify | 15 | 1 | 4 | 4 |
| 16 | plan | 15 | 6921 | 10741 | 10741 |
| 16 | resolve | 15 | 0 | 0 | 0 |
| 16 | retrieve | 15 | 349 | 518 | 518 |
| 16 | bundle | 15 | 0 | 5 | 5 |
| 16 | synthesize | 15 | 3007 | 3763 | 3763 |
| 16 | verify | 15 | 1 | 3 | 3 |
| 64 | plan | 15 | 6418 | 11756 | 11756 |
| 64 | resolve | 13 | 0 | 0 | 0 |
| 64 | retrieve | 13 | 95 | 455 | 455 |
| 64 | bundle | 13 | 0 | 1 | 1 |
| 64 | synthesize | 13 | 2730 | 3827 | 3827 |
| 64 | verify | 13 | 1 | 2 | 2 |
