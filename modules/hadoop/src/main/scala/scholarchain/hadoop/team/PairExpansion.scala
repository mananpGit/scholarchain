package scholarchain.hadoop.team

import scholarchain.core.CoreError
import scholarchain.core.model.{MentionPairCandidate, MentionTeamRecord, Provenance}

/** Coauthor pair expansion and the oversize-team policy.
  *
  * A team of `n` mentions gives exactly `n * (n - 1) / 2` pairs, before any consolidation. A person
  * listed twice on one paper is still two mentions, so that pair is emitted, with core's
  * `sameAuthorKey` set for entity resolution.
  *
  * Policy:
  *   - `n > oversizeThreshold`: `OVERSIZE_AUTHOR_TEAM` is counted, and the team is still expanded
  *     (its pairs have `oversizeTeam = true`).
  *   - `n > expansionLimit`: `OVERSIZE_AUTHOR_TEAM` is counted, the team record stays in the team
  *     output, and it is NOT expanded. One rejected-record line (`oversize-team-not-expanded`, with
  *     the pair count that would have been emitted) makes the omission visible. This holds whichever
  *     of the two values is larger.
  */
object PairExpansion:
  def pairCount(n: Long): Long = if n < 2 then 0L else n * (n - 1) / 2

  enum Decision:
    case Expand(flagOversize: Boolean)
    case NotExpanded

  /** What `OVERSIZE_AUTHOR_TEAM` counts: over either value, so a limit set below the threshold still
    * counts the team it refuses to expand.
    */
  def oversize(n: Int, oversizeThreshold: Int, expansionLimit: Int): Boolean =
    n > oversizeThreshold || n > expansionLimit

  def decide(n: Int, oversizeThreshold: Int, expansionLimit: Int): Decision =
    if n > expansionLimit then Decision.NotExpanded
    else Decision.Expand(n > oversizeThreshold)

  /** Lazily expands, lower position first, so a mapper emits without holding the pairs in memory.
    * Each pair is built and validated by core's contract, which recomputes both mention IDs and the
    * provenance run ID. The mapper must report a `Left`: a failed pair breaks the count.
    */
  def expand(
      team: MentionTeamRecord,
      oversize: Boolean,
      provenance: Provenance
  ): Iterator[Either[List[CoreError], MentionPairCandidate]] =
    val members = team.members.toIndexedSeq
    for
      i <- Iterator.range(0, members.size)
      j <- Iterator.range(i + 1, members.size)
    yield MentionPairCandidate.create(team, members(i), members(j), oversize, provenance)
