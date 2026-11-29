# E retrieval modes: e-retrieval-modes-dev/20261128T212103Z-0f868b (repository experiments/results/raw)

analysis code 100f0b846c85b34e64a5d3f5c218bb56c397af8e (HEAD 17550ca84e63e8f2d69b6df3e18205804204f5e2, dirty=false)

community index: researcher-profile-v1 (0 of 5 collaboration-community-v1 probe hits carry metadata.researcherId (5 carry a res:-shaped entityId, which is a community ID, not a member); fallback researcher-profile-v1)

probe mapping check: {'ids_total': 2, 'ids_checked': 2, 'ids_mapped': 2, 'first_unmapped': None, 'unmapped_by_kind': {}, 'graph_route_failures': 0, 'work_ids_not_checkable': 5}

| group | mode | n | coverage | recall@10 | ndcg@10 | mrr | hit@1 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| all | graph_only | 16 | 1 | 0.884 | 0.979 | 1 | 1 |
| all | vector_only | 23 | 1 | 0.23 | 0.206 | 0.283 | 0.174 |
| all | fused_rrf | 23 | 1 | 0.591 | 0.65 | 0.823 | 0.739 |
| collaborator | graph_only | 14 | 1 | 0.954 | 1 | 1 | 1 |
| collaborator | vector_only | 14 | 1 | 0.107 | 0.0674 | 0.142 | 0 |
| collaborator | fused_rrf | 14 | 1 | 0.669 | 0.722 | 0.893 | 0.786 |
| non_collaborator | graph_only | 2 | 1 | 0.394 | 0.829 | 1 | 1 |
| non_collaborator | vector_only | 9 | 1 | 0.421 | 0.422 | 0.502 | 0.444 |
| non_collaborator | fused_rrf | 9 | 1 | 0.469 | 0.538 | 0.715 | 0.667 |


- Collaborator labels are the COAUTHORED_WITH neighbours the graph route ranks: graph_only on collaborator questions is a correctness check, not comparative evidence (benchmark threat 1).
- Topic and institution seeds are not traversable researcher nodes: no graph list, so fused_rrf equals vector_only order there (fused_inputs).
- precision@K is reported only for questions whose labels_complete is true.
- A mode row with status error counts as an empty list (0); not_run and not_applicable rows are excluded and counted under excluded.
