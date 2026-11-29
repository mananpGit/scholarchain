Derived from f-task-recovery-dev/20261126T143417Z-5e4f7b (repository experiments/results/raw) by experiments/analysis/derive_task_recovery.py; analysis code 100f0b846c85b34e64a5d3f5c218bb56c397af8e (HEAD 17550ca84e63e8f2d69b6df3e18205804204f5e2, dirty=false)

| rep | result | outage_by_probes_s | stop_to_healthy_s | stop_to_replacement_started_s | replacement_task_seen | probe_statuses | idempotency_before | idempotency_after | job_lookup_after | explain_after |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | recovered | 1.21 | 21.9 | 29.7 | True | {"500": 1} | True | False | 404 | 404 |
| 2 | recovered | 3.45 | 31.2 | 33.4 | True | {"500": 4} | True | False | 404 | 404 |
| 3 | recovered | 2.45 | 33.1 | 37.6 | True | {"500": 3} | True | False | 404 | 404 |
