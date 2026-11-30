# Phase 16 offline evaluation: p16-offline-eval/20261130T015925Z-cee40b

Derived from the raw files listed in provenance.json (path and sha256). Every value below is tagged in the raw JSON as measured, computed offline, or not measurable now.

## Group 1: entity resolution (held-out split)

| kind | path | labelled | precision | precision 95% | recall | recall 95% | F1 | coverage |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| researcher-identity | all | 104 | 0.9091 | [0.7884, 0.9641] | 0.8696 | [0.7433, 0.9388] | 0.8889 | 0.7404 |
| researcher-identity | deterministic-bibliographic | 39 | 1 | n/a | 1 | n/a | 1 | 1 |
| researcher-identity | exact-id | 17 | 1 | n/a | 1 | n/a | 1 | 0.8235 |
| researcher-identity | llm-adjudicated | 10 | n/a | n/a | 0 | [0, 0.5615] | n/a | 0 |
| researcher-identity | probabilistic | 38 | 0.6 | [0.3127, 0.8318] | 0.6667 | [0.3542, 0.8794] | 0.6316 | 0.6316 |
| work | all | 41 | 1 | [0.7575, 1] | 0.6 | [0.3866, 0.7812] | 0.75 | 0.7561 |
| work | deterministic-bibliographic | 16 | 1 | n/a | 1 | n/a | 1 | 0.9375 |
| work | exact-id | 18 | 1 | n/a | 0.3333 | n/a | 0.5 | 0.5 |
| work | llm-adjudicated | 0 | n/a | n/a | n/a | n/a | n/a | n/a |
| work | probabilistic | 7 | n/a | n/a | n/a | n/a | n/a | 1 |

Cross-check against evaluation-report.json: 48 of 48 values match; mismatches: 0 (reported, not reconciled).

## Group 2: graph correctness (input held outside the repo)

- CSV sha256 equal to load-report.json: True
- edges 53976, dangling start 0, dangling end 0, integrity rate 1
- duplicate node IDs 0, duplicate edge IDs 0, duplicate (start,end,type,window) 0
- coauthor support rate 1 [0.9998, 1] of 17763; shared-work count >= jointPublicationCount 1 (subset effect)
- mapping-backed provenance checks (not a trace to source records): RESEARCHER nodes 30/30, COAUTHORED_WITH edges 30/30; sourceRunId equals exportRunId for all nodes: True

## Group 3: retrieval (headline runs; probe excluded)

| run | group | mode | metric | n | mean | 95% CI |
| --- | --- | --- | --- | --- | --- | --- |
| 20261128T211227Z-abd8b1 | all | fused_rrf | mrr | 23 | 0.8234 | [0.6884, 0.942] |
| 20261128T211227Z-abd8b1 | all | fused_rrf | ndcg_at_10 | 23 | 0.6498 | [0.5322, 0.7541] |
| 20261128T211227Z-abd8b1 | all | fused_rrf | precision_at_10 | 14 | 0.55 | [0.5214, 0.5857] |
| 20261128T211227Z-abd8b1 | all | fused_rrf | recall_at_10 | 23 | 0.591 | [0.4653, 0.7076] |
| 20261128T211227Z-abd8b1 | all | graph_only | mrr | 16 | 1 | [1, 1] |
| 20261128T211227Z-abd8b1 | all | graph_only | ndcg_at_10 | 16 | 0.9786 | [0.9359, 1] |
| 20261128T211227Z-abd8b1 | all | graph_only | precision_at_10 | 14 | 0.8143 | [0.7429, 0.8857] |
| 20261128T211227Z-abd8b1 | all | graph_only | recall_at_10 | 16 | 0.8842 | [0.7682, 0.9896] |
| 20261128T211227Z-abd8b1 | all | vector_only | mrr | 23 | 0.2826 | [0.1436, 0.4391] |
| 20261128T211227Z-abd8b1 | all | vector_only | ndcg_at_10 | 23 | 0.2061 | [0.08148, 0.3506] |
| 20261128T211227Z-abd8b1 | all | vector_only | precision_at_10 | 14 | 0.07857 | [0.03571, 0.1286] |
| 20261128T211227Z-abd8b1 | all | vector_only | recall_at_10 | 23 | 0.2298 | [0.1036, 0.3702] |
| 20261128T211227Z-abd8b1 | collaborator | fused_rrf | mrr | 14 | 0.8929 | [0.7857, 1] |
| 20261128T211227Z-abd8b1 | collaborator | fused_rrf | ndcg_at_10 | 14 | 0.722 | [0.6606, 0.7836] |
| 20261128T211227Z-abd8b1 | collaborator | fused_rrf | precision_at_10 | 14 | 0.55 | [0.5214, 0.5857] |
| 20261128T211227Z-abd8b1 | collaborator | fused_rrf | recall_at_10 | 14 | 0.6693 | [0.5789, 0.7518] |
| 20261128T211227Z-abd8b1 | collaborator | graph_only | mrr | 14 | 1 | [1, 1] |
| 20261128T211227Z-abd8b1 | collaborator | graph_only | ndcg_at_10 | 14 | 1 | [1, 1] |
| 20261128T211227Z-abd8b1 | collaborator | graph_only | precision_at_10 | 14 | 0.8143 | [0.7429, 0.8857] |
| 20261128T211227Z-abd8b1 | collaborator | graph_only | recall_at_10 | 14 | 0.9543 | [0.8747, 1] |
| 20261128T211227Z-abd8b1 | collaborator | vector_only | mrr | 14 | 0.1418 | [0.0602, 0.2357] |
| 20261128T211227Z-abd8b1 | collaborator | vector_only | ndcg_at_10 | 14 | 0.06742 | [0.03041, 0.1084] |
| 20261128T211227Z-abd8b1 | collaborator | vector_only | precision_at_10 | 14 | 0.07857 | [0.03571, 0.1286] |
| 20261128T211227Z-abd8b1 | collaborator | vector_only | recall_at_10 | 14 | 0.1072 | [0.04362, 0.1873] |
| 20261128T211227Z-abd8b1 | non_collaborator | fused_rrf | mrr | 9 | 0.7153 | [0.4306, 1] |
| 20261128T211227Z-abd8b1 | non_collaborator | fused_rrf | ndcg_at_10 | 9 | 0.5375 | [0.297, 0.7987] |
| 20261128T211227Z-abd8b1 | non_collaborator | fused_rrf | precision_at_10 | 0 | n/a | n/a |
| 20261128T211227Z-abd8b1 | non_collaborator | fused_rrf | recall_at_10 | 9 | 0.4692 | [0.226, 0.747] |
| 20261128T211227Z-abd8b1 | non_collaborator | graph_only | mrr | 2 | 1 | [1, 1] |
| 20261128T211227Z-abd8b1 | non_collaborator | graph_only | ndcg_at_10 | 2 | 0.8291 | [0.6582, 1] |
| 20261128T211227Z-abd8b1 | non_collaborator | graph_only | precision_at_10 | 0 | n/a | n/a |
| 20261128T211227Z-abd8b1 | non_collaborator | graph_only | recall_at_10 | 2 | 0.3939 | [0.3529, 0.4348] |
| 20261128T211227Z-abd8b1 | non_collaborator | vector_only | mrr | 9 | 0.5016 | [0.2153, 0.7917] |
| 20261128T211227Z-abd8b1 | non_collaborator | vector_only | ndcg_at_10 | 9 | 0.4218 | [0.1486, 0.7267] |
| 20261128T211227Z-abd8b1 | non_collaborator | vector_only | precision_at_10 | 0 | n/a | n/a |
| 20261128T211227Z-abd8b1 | non_collaborator | vector_only | recall_at_10 | 9 | 0.4206 | [0.1429, 0.7222] |
| 20261128T212103Z-0f868b | all | fused_rrf | mrr | 23 | 0.8234 | [0.6911, 0.9375] |
| 20261128T212103Z-0f868b | all | fused_rrf | ndcg_at_10 | 23 | 0.6498 | [0.539, 0.7524] |
| 20261128T212103Z-0f868b | all | fused_rrf | precision_at_10 | 14 | 0.55 | [0.5214, 0.5857] |
| 20261128T212103Z-0f868b | all | fused_rrf | recall_at_10 | 23 | 0.591 | [0.4671, 0.7119] |
| 20261128T212103Z-0f868b | all | graph_only | mrr | 16 | 1 | [1, 1] |
| 20261128T212103Z-0f868b | all | graph_only | ndcg_at_10 | 16 | 0.9786 | [0.9359, 1] |
| 20261128T212103Z-0f868b | all | graph_only | precision_at_10 | 14 | 0.8143 | [0.7429, 0.8857] |
| 20261128T212103Z-0f868b | all | graph_only | recall_at_10 | 16 | 0.8842 | [0.7731, 0.9792] |
| 20261128T212103Z-0f868b | all | vector_only | mrr | 23 | 0.2826 | [0.1461, 0.441] |
| 20261128T212103Z-0f868b | all | vector_only | ndcg_at_10 | 23 | 0.2061 | [0.08391, 0.3556] |
| 20261128T212103Z-0f868b | all | vector_only | precision_at_10 | 14 | 0.07857 | [0.03571, 0.1286] |
| 20261128T212103Z-0f868b | all | vector_only | recall_at_10 | 23 | 0.2298 | [0.1052, 0.3789] |
| 20261128T212103Z-0f868b | collaborator | fused_rrf | mrr | 14 | 0.8929 | [0.7857, 1] |
| 20261128T212103Z-0f868b | collaborator | fused_rrf | ndcg_at_10 | 14 | 0.722 | [0.6598, 0.7831] |
| 20261128T212103Z-0f868b | collaborator | fused_rrf | precision_at_10 | 14 | 0.55 | [0.5214, 0.5857] |
| 20261128T212103Z-0f868b | collaborator | fused_rrf | recall_at_10 | 14 | 0.6693 | [0.5716, 0.7527] |
| 20261128T212103Z-0f868b | collaborator | graph_only | mrr | 14 | 1 | [1, 1] |
| 20261128T212103Z-0f868b | collaborator | graph_only | ndcg_at_10 | 14 | 1 | [1, 1] |
| 20261128T212103Z-0f868b | collaborator | graph_only | precision_at_10 | 14 | 0.8143 | [0.7429, 0.8857] |
| 20261128T212103Z-0f868b | collaborator | graph_only | recall_at_10 | 14 | 0.9543 | [0.8747, 1] |
| 20261128T212103Z-0f868b | collaborator | vector_only | mrr | 14 | 0.1418 | [0.05893, 0.2376] |
| 20261128T212103Z-0f868b | collaborator | vector_only | ndcg_at_10 | 14 | 0.06742 | [0.03114, 0.1068] |
| 20261128T212103Z-0f868b | collaborator | vector_only | precision_at_10 | 14 | 0.07857 | [0.03571, 0.1286] |
| 20261128T212103Z-0f868b | collaborator | vector_only | recall_at_10 | 14 | 0.1072 | [0.04442, 0.185] |
| 20261128T212103Z-0f868b | non_collaborator | fused_rrf | mrr | 9 | 0.7153 | [0.4282, 0.9259] |
| 20261128T212103Z-0f868b | non_collaborator | fused_rrf | ndcg_at_10 | 9 | 0.5375 | [0.2881, 0.7836] |
| 20261128T212103Z-0f868b | non_collaborator | fused_rrf | precision_at_10 | 0 | n/a | n/a |
| 20261128T212103Z-0f868b | non_collaborator | fused_rrf | recall_at_10 | 9 | 0.4692 | [0.2232, 0.7418] |
| 20261128T212103Z-0f868b | non_collaborator | graph_only | mrr | 2 | 1 | [1, 1] |
| 20261128T212103Z-0f868b | non_collaborator | graph_only | ndcg_at_10 | 2 | 0.8291 | [0.6582, 1] |
| 20261128T212103Z-0f868b | non_collaborator | graph_only | precision_at_10 | 0 | n/a | n/a |
| 20261128T212103Z-0f868b | non_collaborator | graph_only | recall_at_10 | 2 | 0.3939 | [0.3529, 0.4348] |
| 20261128T212103Z-0f868b | non_collaborator | vector_only | mrr | 9 | 0.5016 | [0.2115, 0.7949] |
| 20261128T212103Z-0f868b | non_collaborator | vector_only | ndcg_at_10 | 9 | 0.4218 | [0.1395, 0.7267] |
| 20261128T212103Z-0f868b | non_collaborator | vector_only | precision_at_10 | 0 | n/a | n/a |
| 20261128T212103Z-0f868b | non_collaborator | vector_only | recall_at_10 | 9 | 0.4206 | [0.1429, 0.7222] |

Limits: E limits: harness reciprocal-rank fusion, oracle graph seeds, circular collaborator labels, community index fell back to researcher-profile-v1.

## Group 4: answer quality (D1; the answer is the unit)

| run | answers | answers with claims | all claims verified | mean per-answer support | claims | distinct claim IDs | withheld rate (pooled) | abstentions | ID accuracy | numbers checked | numbers matching |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 20261126T135950Z-749c1c | 60 | 57 | 37 | 0.6491 | 94 | 8 | 0.1915 | 5 {'NO_VERIFIED_CLAIMS': 2, 'PLAN_INVALID': 3} | 1 | 146 | 146 |
| 20261126T141634Z-da4249 | 60 | 56 | 32 | 0.5714 | 89 | 4 | 0.2472 | 6 {'NO_VERIFIED_CLAIMS': 2, 'PLAN_INVALID': 4} | 1 | 128 | 128 |

Live answer window: not run: cost cap (estimate: about 2-3 h of stack time, roughly 3-6 USD AWS, under 1 USD Anthropic, about 4-5 h human effort).

## Group 5: D1 latency per run and concurrency level (answered requests only; nearest rank)

resampling by question is impossible: all 136 requests asked one question (question_index 0). Uncertainty is the run-to-run spread.

| level | answered by run | p50 ms by run | p50 spread | p95 ms by run | p95 spread |
| --- | --- | --- | --- | --- | --- |
| 1 | {'20261126T135950Z-749c1c': 15, '20261126T141634Z-da4249': 15} | {'20261126T135950Z-749c1c': 11485.2, '20261126T141634Z-da4249': 9419.2} | 2066 | {'20261126T135950Z-749c1c': 15920.0, '20261126T141634Z-da4249': 15898.5} | 21.5 |
| 16 | {'20261126T135950Z-749c1c': 15, '20261126T141634Z-da4249': 15} | {'20261126T135950Z-749c1c': 22267.3, '20261126T141634Z-da4249': 26186.2} | 3919 | {'20261126T135950Z-749c1c': 39195.7, '20261126T141634Z-da4249': 43127.5} | 3932 |
| 4 | {'20261126T135950Z-749c1c': 15, '20261126T141634Z-da4249': 15} | {'20261126T135950Z-749c1c': 9426.6, '20261126T141634Z-da4249': 9512.7} | 86.1 | {'20261126T135950Z-749c1c': 17984.8, '20261126T141634Z-da4249': 13581.2} | 4404 |
| 64 | {'20261126T135950Z-749c1c': 15, '20261126T141634Z-da4249': 15} | {'20261126T135950Z-749c1c': 26157.7, '20261126T141634Z-da4249': 19968.4} | 6189 | {'20261126T135950Z-749c1c': 45146.2, '20261126T141634Z-da4249': 43048.4} | 2098 |

p99: not estimable at any level (n < 100). The all-levels pooled figures in the raw JSON mix concurrency levels.

Quotes verified in their sources: 17 of 17.

## Group 6: agentic factory (approximate; self-reported, keyword counts)

- BLOCKED-ON lines 8, non-none MANUAL ACTION REQUIRED lines 41, repair files 18 (all approximate)
- Cut: first-pass acceptance, reviewer severity counts, refusal counts (not reliable by keyword; see g6-factory.json 'cut')

## Group 7: reproducibility

- clean-checkout build: True

Determinism (two stage runs): BYTE-IDENTICAL.

