Derived from d1-query-load-1task-dev/20261126T135950Z-749c1c (repository experiments/results/raw) by experiments/analysis/derive_query_load.py; analysis code 100f0b846c85b34e64a5d3f5c218bb56c397af8e (HEAD 17550ca84e63e8f2d69b6df3e18205804204f5e2, dirty=false)

| concurrency | status | attempts | throttled_fraction | admitted | answered | error_rate | admitted_rps | p50_ms | p95_ms | p99_ms | p99_estimable | ecs_running_max | ecs_cpu_max | dynamodb_throttle_events |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | ran | 15 | 0 | 15 | 15 | 0 | 0.0922 | 11485 | 15920 | 15920 | False | 1 | 9.82 | n/a |
| 4 | ran | 15 | 0 | 15 | 15 | 0 | 0.413 | 9427 | 17985 | 17985 | False | 1 | 4.94 | n/a |
| 16 | ran | 16 | 0.0625 | 15 | 15 | 0 | 7.5 | 22267 | 39196 | 39196 | False | 1 | 5.38 | n/a |
| 64 | ran | 20 | 0.25 | 15 | 15 | 0 | 25.2 | 26158 | 45146 | 45146 | False | 1 | 5.37 | n/a |

Per-stage latency (answered requests)

| concurrency | stage | n | p50_ms | p95_ms | max_ms |
| --- | --- | --- | --- | --- | --- |
| 1 | plan | 15 | 5428 | 11032 | 11032 |
| 1 | resolve | 14 | 0 | 1 | 1 |
| 1 | retrieve | 14 | 208 | 1378 | 1378 |
| 1 | bundle | 14 | 1 | 14 | 14 |
| 1 | synthesize | 14 | 2807 | 4319 | 4319 |
| 1 | verify | 14 | 3 | 64 | 64 |
| 4 | plan | 15 | 5572 | 11918 | 11918 |
| 4 | resolve | 13 | 0 | 0 | 0 |
| 4 | retrieve | 13 | 349 | 515 | 515 |
| 4 | bundle | 13 | 0 | 5 | 5 |
| 4 | synthesize | 13 | 3220 | 3678 | 3678 |
| 4 | verify | 13 | 3 | 16 | 16 |
| 16 | plan | 15 | 6105 | 8958 | 8958 |
| 16 | resolve | 15 | 0 | 0 | 0 |
| 16 | retrieve | 15 | 169 | 505 | 505 |
| 16 | bundle | 15 | 0 | 3 | 3 |
| 16 | synthesize | 15 | 2877 | 3916 | 3916 |
| 16 | verify | 15 | 2 | 4 | 4 |
| 64 | plan | 15 | 6889 | 11498 | 11498 |
| 64 | resolve | 15 | 0 | 0 | 0 |
| 64 | retrieve | 15 | 79 | 418 | 418 |
| 64 | bundle | 15 | 0 | 1 | 1 |
| 64 | synthesize | 15 | 2567 | 3529 | 3529 |
| 64 | verify | 15 | 1 | 9 | 9 |
