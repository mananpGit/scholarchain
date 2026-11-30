# Human rating rubric for the Phase 16 D1 answer sample

File: experiments/evaluation/p16/human-rating-sheet.csv (20 answers drawn with the manifest seed
from the two published D1 runs; experiments/manifests/p16-offline-eval.json). Ratings are blank.
The rater is a human who did not write the answers. Rate each row on its own; do not change any
column except usefulness_1_to_5, clarity_1_to_5 and notes.

Usefulness (1-5): does the answer help someone who asked the question?
  1 no useful content, or wrong about what it claims
  2 mostly unhelpful; the useful part is hard to find
  3 partly answers the question; important parts missing
  4 answers the question with minor gaps
  5 fully answers the question, within what the evidence supports
  An abstention that is the right call for the evidence can score 3-5; say why in notes.

Clarity (1-5): can a reader tell what is claimed and how sure the system is?
  1 confusing or contradictory
  2 hard to follow; verified and unverified statements are mixed up
  3 understandable with effort
  4 clear, with minor wording problems
  5 clear and concise; verified and unverified content clearly separated

Notes: free text. Do not paste host names, account IDs, bucket names or personal data.
Caveat: D1 repeated one question, so the sample covers one question only.
Caveat: the 20 rows hold only 5 distinct answer texts; rate each row anyway, and note when a row repeats an earlier text.
Column cited_entity_ids lists the res:/work:/ven:/inst:/topic: IDs of the evidence items each answer's claims cite; cited_ids lists the evd: evidence IDs.
