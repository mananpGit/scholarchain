package scholarchain.er.policy

import scholarchain.core.model.MatchEntityKind

/** Which stage of the ordered policy produced a decision. Paths run in this order, and the first
  * path that decides wins:
  *
  *   1. `exact-id`: authoritative identifiers (J04b exact-identifier groups resolved before any
  *      candidate is scored, then identifier agreement or disagreement carried on the candidate).
  *   2. `deterministic-bibliographic`: fixed rules over curated source keys and bibliographic
  *      equality.
  *   3. `probabilistic`: the weighted score against the accept and reject thresholds.
  *   4. `llm-adjudicated`: the bounded unresolved sub-band sent to the LLM adjudicator.
  */
enum MatchPath(val wire: String, val order: Int):
  case ExactId extends MatchPath("exact-id", 1)
  case DeterministicBibliographic extends MatchPath("deterministic-bibliographic", 2)
  case Probabilistic extends MatchPath("probabilistic", 3)
  case LlmAdjudicated extends MatchPath("llm-adjudicated", 4)

object MatchPath:
  def fromWire(s: String): Option[MatchPath] = values.find(_.wire == s)

/** Researcher-identity resolution (author mentions) versus work resolution. */
enum ResolutionKind(val wire: String):
  case ResearcherIdentity extends ResolutionKind("researcher-identity")
  case Work extends ResolutionKind("work")

object ResolutionKind:
  def of(kind: MatchEntityKind): Option[ResolutionKind] = kind match
    case MatchEntityKind.Researcher => Some(ResearcherIdentity)
    case MatchEntityKind.Work => Some(Work)
    case MatchEntityKind.Institution => None

  def fromWire(s: String): Option[ResolutionKind] = values.find(_.wire == s)
