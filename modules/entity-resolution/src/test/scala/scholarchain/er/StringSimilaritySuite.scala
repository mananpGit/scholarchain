package scholarchain.er

import scholarchain.er.features.StringSimilarity.*

class StringSimilaritySuite extends munit.FunSuite:
  test("Jaro-Winkler matches the textbook values") {
    assertEqualsDouble(jaro("martha", "marhta"), 0.9444, 1e-4)
    assertEqualsDouble(jaroWinkler("martha", "marhta"), 0.9611, 1e-4)
    assertEqualsDouble(jaroWinkler("dixon", "dicksonx"), 0.8133, 1e-4)
    assertEqualsDouble(jaroWinkler("same", "same"), 1.0, 0.0)
    assertEqualsDouble(jaroWinkler("", "x"), 0.0, 0.0)
  }

  test("Levenshtein similarity") {
    assertEqualsDouble(levenshteinSimilarity("kitten", "sitting"), 1.0 - 3.0 / 7.0, 1e-9)
    assertEqualsDouble(levenshteinSimilarity("", ""), 1.0, 0.0)
    assertEqualsDouble(levenshteinSimilarity("abc", ""), 0.0, 0.0)
  }

  test("Jaccard and LCS ratio") {
    assertEqualsDouble(jaccard(Set(1, 2, 3), Set(2, 3, 4)), 0.5, 1e-9)
    assertEqualsDouble(jaccard(Set.empty[Int], Set.empty[Int]), 0.0, 0.0)
    assertEqualsDouble(lcsRatio(IndexedSeq("a", "b", "c"), IndexedSeq("a", "c")), 2.0 / 3.0, 1e-9)
    assertEqualsDouble(lcsRatio(IndexedSeq.empty[String], IndexedSeq("a")), 0.0, 0.0)
  }
