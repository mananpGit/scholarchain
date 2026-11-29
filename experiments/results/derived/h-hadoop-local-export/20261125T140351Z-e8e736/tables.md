Derived from h-hadoop-local-export/20261125T140351Z-e8e736 (repository experiments/results/raw) by experiments/analysis/derive_hadoop_local.py; analysis code 100f0b846c85b34e64a5d3f5c218bb56c397af8e (HEAD 17550ca84e63e8f2d69b6df3e18205804204f5e2, dirty=false)

| stage | dataset | input_run1 | output_run1 | rejected_run1 | equal_run1_run2 | input_minus_accepted_rejected |
| --- | --- | --- | --- | --- | --- | --- |
| J01-DblpExtract | dblp | 334646 | 296247 | 34626 | True | 0 |
| J02-SourceNormalize | crossref | 10 | 10 | 0 | True | 0 |
| J02-SourceNormalize | openalex | 4006 | 4004 | 2 | True | 0 |
| J02-SourceNormalize | opencitations | 248 | 1746 | 1 | True | 0 |
| J02-SourceNormalize | ror | 15 | 15 | 0 | True | 0 |
| J03-ExactIdentifierIndex | crossref | 42 | 10 | 0 | True | 0 |
| J03-ExactIdentifierIndex | dblp | 1226951 | 478870 | 0 | True | 0 |
| J03-ExactIdentifierIndex | openalex | 27573 | 36895 | 0 | True | 0 |
| J03-ExactIdentifierIndex | opencitations | 988 | 540 | 0 | True | 0 |
| J03-ExactIdentifierIndex | ror | 15 | 15 | 0 | True | 0 |
| J04a-ExactClaimAttach | crossref+dblp+openalex+opencitations+ror | 516330 | 516318 | 0 | True | 0 |
| J04b-ExactIdentifierJoin | crossref+dblp+openalex+opencitations+ror | 516318 | 39101 | 0 | True | 0 |
| J05a-BlockMembers | crossref+dblp+openalex | 1242570 | 1242570 | 0 | True | 0 |
| J05b-BlockingKey | crossref+dblp+openalex | 1242570 | 3932326 | 0 | True | 0 |
| J05c-BlockingKeyFallback | crossref+dblp+openalex | 1041389 | 852240 | 0 | True | 0 |
| J06a-CandidatePairs | crossref+dblp+openalex | 4784566 | 12748195 | 0 | True | 0 |
| J06b-CandidateJoin | crossref+dblp+openalex | 12748195 | 9396720 | 0 | True | 0 |
| J07-PublicationTeam | crossref | 42 | 10 | 0 | True | 0 |
| J07-PublicationTeam | dblp | 1224669 | 296247 | 0 | True | 0 |
| J07-PublicationTeam | openalex | 17859 | 4004 | 0 | True | 0 |
| J08-CoauthorPairExpansion | crossref | 10 | 49 | 0 | True | 0 |
| J08-CoauthorPairExpansion | dblp | 296247 | 1606124 | 0 | True | 0 |
| J08-CoauthorPairExpansion | openalex | 4004 | 28161 | 0 | True | 0 |
| J09-GraphCandidateExport | crossref+dblp+openalex+opencitations+ror | 5129938 | 300261 | 0 | True | 236 |
