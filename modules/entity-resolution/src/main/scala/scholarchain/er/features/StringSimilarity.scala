package scholarchain.er.features

/** Pure string comparisons used by scoring features. They compare already-normalised text and do
  * not normalise anything themselves: normalisation is core's (`Normalization.personName`,
  * `Normalization.title`).
  */
object StringSimilarity:

  /** Jaro similarity in [0, 1]; 1 for two empty strings. */
  def jaro(a: String, b: String): Double =
    if a == b then 1.0
    else if a.isEmpty || b.isEmpty then 0.0
    else
      val window = math.max(0, math.max(a.length, b.length) / 2 - 1)
      val aMatched = new Array[Boolean](a.length)
      val bMatched = new Array[Boolean](b.length)
      var matches = 0
      var i = 0
      while i < a.length do
        val lo = math.max(0, i - window)
        val hi = math.min(b.length - 1, i + window)
        var j = lo
        var found = false
        while !found && j <= hi do
          if !bMatched(j) && a.charAt(i) == b.charAt(j) then
            aMatched(i) = true
            bMatched(j) = true
            matches += 1
            found = true
          j += 1
        i += 1
      if matches == 0 then 0.0
      else
        var transpositions = 0
        var k = 0
        i = 0
        while i < a.length do
          if aMatched(i) then
            while !bMatched(k) do k += 1
            if a.charAt(i) != b.charAt(k) then transpositions += 1
            k += 1
          i += 1
        val m = matches.toDouble
        (m / a.length + m / b.length + (m - transpositions / 2.0) / m) / 3.0

  /** Jaro-Winkler with prefix scale 0.1 and a maximum common prefix of 4. */
  def jaroWinkler(a: String, b: String): Double =
    val j = jaro(a, b)
    val prefix = a.iterator.zip(b.iterator).take(4).takeWhile(_ == _).size
    j + prefix * 0.1 * (1.0 - j)

  /** 1 - Levenshtein distance / max length, in [0, 1]; 1 for two empty strings. */
  def levenshteinSimilarity(a: String, b: String): Double =
    if a == b then 1.0
    else
      val n = a.length
      val m = b.length
      if n == 0 || m == 0 then 0.0
      else
        var prev = Array.tabulate(m + 1)(identity)
        var cur = new Array[Int](m + 1)
        var i = 1
        while i <= n do
          cur(0) = i
          var j = 1
          while j <= m do
            val cost = if a.charAt(i - 1) == b.charAt(j - 1) then 0 else 1
            cur(j) = math.min(math.min(cur(j - 1) + 1, prev(j) + 1), prev(j - 1) + cost)
            j += 1
          val t = prev
          prev = cur
          cur = t
          i += 1
        1.0 - prev(m).toDouble / math.max(n, m).toDouble

  /** |A intersect B| / |A union B|; 0 when both are empty. */
  def jaccard[A](a: Set[A], b: Set[A]): Double =
    val union = (a union b).size
    if union == 0 then 0.0 else (a intersect b).size.toDouble / union.toDouble

  /** Length of the longest common subsequence divided by the longer sequence; 0 if either is empty.
    */
  def lcsRatio[A](a: IndexedSeq[A], b: IndexedSeq[A]): Double =
    if a.isEmpty || b.isEmpty then 0.0
    else
      val dp = Array.ofDim[Int](a.length + 1, b.length + 1)
      for
        i <- 1 to a.length
        j <- 1 to b.length
      do
        dp(i)(j) =
          if a(i - 1) == b(j - 1) then dp(i - 1)(j - 1) + 1
          else math.max(dp(i - 1)(j), dp(i)(j - 1))
      dp(a.length)(b.length).toDouble / math.max(a.length, b.length).toDouble
