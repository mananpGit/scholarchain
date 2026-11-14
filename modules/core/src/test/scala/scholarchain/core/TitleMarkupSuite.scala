package scholarchain.core

import scholarchain.core.ids.Normalization

/** Title step M: markup (tags, entities, inline LaTeX math) never leaks into a normalised title. */
class TitleMarkupSuite extends munit.FunSuite:

  private def title(s: String) = Normalization.title(s)

  test("an inline tag inside a word does not split it") {
    assertEquals(title("<u>h</u>eterogeneous"), Right("heterogeneous"))
    assertEquals(title("<i>In situ</i> learning"), Right("in situ learning"))
    assertEquals(title("H<sub>2</sub>O splitting"), Right("h2o splitting"))
    assertEquals(title("O(n<sup>2</sup>) sorting"), Right("o n2 sorting"))
  }

  test("JATS and MathML tags are removed, including namespaced ones and attributes") {
    assertEquals(title("<scp>Bert</scp> for <sc>NLP</sc>"), Right("bert for nlp"))
    assertEquals(title("<jats:italic>Deep</jats:italic> nets"), Right("deep nets"))
    assertEquals(
      title(
        "Bounds for <mml:math xmlns:mml=\"http://www.w3.org/1998/Math/MathML\">" +
          "<mml:mi>k</mml:mi></mml:math>-means"
      ),
      Right("bounds for k means")
    )
    assertEquals(
      title("<inline-formula><tex-math id='t1'>x</tex-math></inline-formula> graphs"),
      Right("x graphs")
    )
    assertEquals(title("<span class=\"a\" style='b'>Graph</span>s"), Right("graphs"))
  }

  test("MathML annotations, which repeat the formula, are removed with their content") {
    assertEquals(
      title(
        "<math><semantics><mi>k</mi><annotation encoding=\"application/x-tex\">k</annotation>" +
          "</semantics></math>NN search"
      ),
      Right("knn search")
    )
  }

  test("line and block breaks separate words") {
    assertEquals(title("Graphs<br/>Networks"), Right("graphs networks"))
    assertEquals(title("Graphs<p>Networks</p>"), Right("graphs networks"))
  }

  test("text that only looks like a tag is kept") {
    assertEquals(title("a < b and c > d"), Right("a b and c d"))
    assertEquals(title("n<p elements in p>2 rounds"), Right("n p elements in p 2 rounds"))
    assertEquals(title("<unknown>tag</unknown>"), Right("unknown tag unknown"))
  }

  test("HTML entities are decoded before folding") {
    assertEquals(title("Search &amp; Rescue"), Right("search rescue"))
    assertEquals(title("M&uuml;ller&#39;s graphs"), Right("muller s graphs"))
    assertEquals(title("&alpha;-Synuclein"), Right("α synuclein"))
    assertEquals(title("caf&#233; &#x00E9;t&eacute;"), Right("cafe ete"))
    assertEquals(title("learn&shy;ing"), Right("learning"))
    assertEquals(title("&lt;i&gt;Escaped&lt;/i&gt; markup"), Right("escaped markup"))
  }

  test("unknown and invalid entities are kept as written") {
    assertEquals(title("a &bogus; b"), Right("a bogus b"))
    assertEquals(title("a &#xD800; b"), Right("a xd800 b"))
    assertEquals(title("a &#0; b"), Right("a 0 b"))
    // One decoding pass only.
    assertEquals(title("&amp;lt;"), Right("lt"))
  }

  test("inline LaTeX math keeps its content and drops its delimiters") {
    assertEquals(title("$m$-estimators"), Right("m estimators"))
    assertEquals(title("$k$NN classifiers"), Right("knn classifiers"))
    assertEquals(title("Robust $\\ell_1$ regression"), Right("robust ell 1 regression"))
    assertEquals(title("$\\mathcal{O}(n \\log n)$ sorting"), Right("o n log n sorting"))
    assertEquals(title("$\\alpha$-synuclein"), title("&alpha;-synuclein"))
    assertEquals(title("$$x^{2}$$ bounds"), Right("x 2 bounds"))
    assertEquals(title("\\(\\mathbb{R}^n\\) embeddings"), Right("r n embeddings"))
    assertEquals(title("costs $5 and $10"), Right("costs 5 and 10"))
  }

  test("markup-only titles are rejected") {
    assert(title("<i></i>").isLeft)
    assert(title("&nbsp;").isLeft)
    assert(title("$ $").isLeft)
  }

  test("titles with markup normalise idempotently") {
    Seq(
      "<u>h</u>eterogeneous",
      "$\\mathcal{O}(n)$ &amp; <mml:mi>x</mml:mi>",
      "&lt;b&gt;x&lt;/b&gt;",
      "caf&eacute;"
    ).foreach { s =>
      val once = title(s).getOrElse(fail(s"$s did not normalise"))
      assertEquals(title(once), Right(once), s)
    }
  }

  test("plain titles are unchanged by step M (same as the v3 rule)") {
    Seq(
      "Stable Identifiers for Scholarly Graphs",
      "Müller’s Über-Graph",
      "Eﬃcient ＡＩ",
      "Graphs, 2nd ed.",
      "Foo™ bar"
    ).foreach(s => assertEquals(title(s), Normalization.titleV3(s), s))
  }

  test("the v3 rule still lets markup leak, as Phase 4 output recorded it") {
    assertEquals(Normalization.titleV3("<u>h</u>eterogeneous"), Right("u h u eterogeneous"))
  }
