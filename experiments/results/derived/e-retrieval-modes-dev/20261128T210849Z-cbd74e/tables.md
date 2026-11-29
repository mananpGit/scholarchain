# E retrieval modes: e-retrieval-modes-dev/20261128T210849Z-cbd74e (repository experiments/results/raw)

analysis code 100f0b846c85b34e64a5d3f5c218bb56c397af8e (HEAD 17550ca84e63e8f2d69b6df3e18205804204f5e2, dirty=false)

community index: researcher-profile-v1 (0 of 5 collaboration-community-v1 probe hits carry metadata.researcherId (5 carry a res:-shaped entityId, which is a community ID, not a member); fallback researcher-profile-v1)

probe mapping check: {'ids_total': 2, 'ids_checked': 2, 'ids_mapped': 2, 'first_unmapped': None, 'unmapped_by_kind': {}, 'graph_route_failures': 0, 'work_ids_not_checkable': 5}

| group | mode | n | coverage | recall@10 | ndcg@10 | mrr | hit@1 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| all | graph_only | 0 | n/a | n/a | n/a | n/a | n/a |
| all | vector_only | 0 | n/a | n/a | n/a | n/a | n/a |
| all | fused_rrf | 0 | n/a | n/a | n/a | n/a | n/a |
| collaborator | graph_only | 0 | n/a | n/a | n/a | n/a | n/a |
| collaborator | vector_only | 0 | n/a | n/a | n/a | n/a | n/a |
| collaborator | fused_rrf | 0 | n/a | n/a | n/a | n/a | n/a |
| non_collaborator | graph_only | 0 | n/a | n/a | n/a | n/a | n/a |
| non_collaborator | vector_only | 0 | n/a | n/a | n/a | n/a | n/a |
| non_collaborator | fused_rrf | 0 | n/a | n/a | n/a | n/a | n/a |


- Collaborator labels are the COAUTHORED_WITH neighbours the graph route ranks: graph_only on collaborator questions is a correctness check, not comparative evidence (benchmark threat 1).
- Topic and institution seeds are not traversable researcher nodes: no graph list, so fused_rrf equals vector_only order there (fused_inputs).
- precision@K is reported only for questions whose labels_complete is true.
- A mode row with status error counts as an empty list (0); not_run and not_applicable rows are excluded and counted under excluded.
