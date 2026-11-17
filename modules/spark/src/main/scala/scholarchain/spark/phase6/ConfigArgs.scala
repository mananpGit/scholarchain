package scholarchain.spark.phase6

/** Argument rules shared by the Phase 6 round configurations. */
object ConfigArgs:

  /** `--git-dirty` is required and must be exactly `true` or `false`. It is not inferred: the
    * operator states whether the working tree had uncommitted changes, and a run cannot record a
    * clean tree by omission (review finding M2).
    */
  def gitDirty(value: Option[String]): Either[String, Boolean] = value match
    case Some("true") => Right(true)
    case Some("false") => Right(false)
    case Some(other) => Left(s"bad --git-dirty '$other': must be true or false")
    case None => Left("missing --git-dirty (required: true or false)")
