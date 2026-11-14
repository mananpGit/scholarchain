package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*

/** Shared normalisation: person names, initials, the OpenAlex and Semantic Scholar identifier
  * rules, and the identifier-type dispatch. Title and the other identifier rules are also covered
  * in `StableIdSuite`.
  */
class NormalizationSuite extends munit.FunSuite:
  import Fixtures.*

  private val validCodePoints: Iterator[Int] =
    (0 to Character.MAX_CODE_POINT).iterator.filterNot(cp =>
      cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE
    )

  // ---- person names ---------------------------------------------------------------------

  test("person names: case, diacritics, punctuation, whitespace, compatibility forms") {
    assertEquals(Normalization.personName("Josiah Carberry"), Right("josiah carberry"))
    assertEquals(Normalization.personName("  Josiah   CARBERRY "), Right("josiah carberry"))
    assertEquals(Normalization.personName("J.-P. Müller"), Right("j p muller"))
    assertEquals(Normalization.personName("José"), Right("jose"))
    assertEquals(Normalization.personName("José"), Right("jose"))
    assertEquals(Normalization.personName("Ｊｏ"), Right("jo"))
    assertEquals(Normalization.personName("İpek"), Right("ipek"))
  }

  test("person names: every apostrophe spelling is removed, not turned into a token break") {
    Seq("O'Brien", "O’Brien", "OʼBrien", "O`Brien", "O´Brien", "O＇Brien", "OBrien")
      .foreach(n => assertEquals(Normalization.personName(n), Right("obrien"), n))
  }

  test("person names keep token order and digits, so no matching judgement is hidden here") {
    assertEquals(Normalization.personName("Carberry, Josiah"), Right("carberry josiah"))
    assertEquals(Normalization.personName("Wei Wang 0001"), Right("wei wang 0001"))
  }

  test("person names need a letter") {
    Seq("", "   ", "?!", "0001", "---").foreach { n =>
      assertEquals(
        Normalization.personName(n),
        Left(CoreError.InvalidField("name", "name has no letters")),
        n
      )
    }
    assert(Normalization.personName(null).isLeft)
  }

  test("initials: first character of each token, in order, without digit tokens") {
    assertEquals(Normalization.personInitials("Josiah S. Carberry"), Right("j s c"))
    assertEquals(Normalization.personInitials("J.-P. Müller"), Right("j p m"))
    assertEquals(Normalization.personInitials("Wei Wang 0001"), Right("w w"))
    assertEquals(Normalization.personInitials("Émile"), Right("e"))
    // A supplementary-plane letter is one initial, not half a surrogate pair.
    assertEquals(Normalization.personInitials("𐐨bc def"), Right("𐐨 d"))
    assert(Normalization.personInitials("0001").isLeft)
  }

  // ---- invisible format characters ------------------------------------------------------

  /** Zero-width space, non-joiner, joiner, word joiner, BOM, soft hyphen, two bidi marks. */
  private val FormatCharacters =
    Seq("​", "‌", "‍", "⁠", "﻿", "­", "‎", "‫")

  test("a format character inside a name is removed and never splits a token") {
    FormatCharacters.foreach { f =>
      assertEquals(Normalization.personName(s"An${f}n Lee"), Right("ann lee"), f)
      assertEquals(Normalization.personName(s"Ann$f Lee"), Right("ann lee"), f)
      assertEquals(Normalization.personInitials(s"An${f}n Lee"), Right("a l"), f)
    }
  }

  test("a format character does not put a name into another person's block") {
    assertEquals(Normalization.personName("Wei​Wang"), Right("weiwang"))
    assertEquals(Normalization.personInitials("Wei​Wang"), Right("w"))
    assertNotEquals(Normalization.personName("Wei​Wang"), Normalization.personName("Wei Wang"))
  }

  test("a format character inside a title is removed and never splits a token") {
    FormatCharacters.foreach { f =>
      assertEquals(Normalization.title(s"Deep$f learn${f}ing"), Right("deep learning"), f)
    }
  }

  test("format characters at the edges still change nothing, and alone are not a name") {
    FormatCharacters.foreach { f =>
      assertEquals(Normalization.personName(s"${f}Ann Lee$f"), Right("ann lee"), f)
      assert(Normalization.personName(f).isLeft, f)
      assert(Normalization.title(f).isLeft, f)
    }
  }

  test("a format character beside an apostrophe does not split the name") {
    assertEquals(Normalization.personName("O​'Brien"), Right("obrien"))
    assertEquals(Normalization.personName("O'​Brien"), Right("obrien"))
  }

  test("visible separators still split, and stable IDs ignore names and titles") {
    assertEquals(Normalization.personName("Wei Wang"), Right("wei wang"))
    assertEquals(Normalization.personName("Wei-Wang"), Right("wei wang"))
    assertEquals(
      StableIds.mentionId(workKey, 0).map(_.value),
      Right("mnt:44fed180be51eaeb9bd4412503678232")
    )
  }

  // ---- invisible and control characters in identifiers ----------------------------------

  private val Refused = Seq(
    "\u0000", // NUL
    "\u0001",
    "\u001F",
    "\u007F", // DEL
    "\u0085", // C1
    "\u009F",
    " ", // no-break space
    " ", // em space
    " ", // line separator
    "​", // zero-width space
    "‍",
    "﻿",
    "­",
    "\uD83D", // lone surrogate
    "" // private use
  )

  test("a DOI with a control, format, or separator character inside it is refused") {
    assert(Normalization.doi("10.1000/ab").isRight)
    Refused.foreach { c =>
      val where = f"U+${c.charAt(0).toInt}%04X"
      Normalization.doi(s"10.1000/a${c}b") match
        case Left(CoreError.MalformedId("doi", _, _)) => ()
        case other => fail(s"$where: expected a refusal, got $other")
    }
  }

  test("a refused DOI is refused through every path that reaches the DOI rule") {
    val bad = "10.1000/a\u0000b"
    assert(Normalization.identifier(IdentifierType.Doi, bad).isLeft)
    assert(WorkAnchor.doi(bad).isLeft)
    assert(StableIds.workIdFor(workKey, Some(bad)).isLeft)
  }

  test("DOI suffix punctuation and non-ASCII letters stay valid") {
    Seq("10.1000/a(b)<c>;d", "10.1000/a:b_c-d.e", "10.1000/café").foreach { d =>
      assertEquals(Normalization.doi(d), Right(d), d)
    }
  }

  test("every identifier rule and the generic key rule refuse NUL and C1 controls inside a value") {
    val valid: Seq[(String, String => Either[CoreError, String], String, String)] = Seq(
      ("doi", Normalization.doi, "10.1000/a", "b"),
      ("arxiv", Normalization.arxiv, "2101.", "00001"),
      ("orcid", Normalization.orcid, "0000-0002-", "1825-0097"),
      ("ror", Normalization.ror, "03yrm", "5c26"),
      ("openalex", Normalization.openAlex, "W27", "41"),
      ("semanticscholar", Normalization.semanticScholar, "2154", "16146"),
      ("source-key", Normalization.sourceKey, "conf/", "kdd")
    )
    valid.foreach { (name, rule, head, tail) =>
      assert(rule(head + tail).isRight, s"$name control")
      Seq("\u0000", "\u0001", "\u007F", "\u0085").foreach { c =>
        assert(rule(head + c + tail).isLeft, f"$name U+${c.charAt(0).toInt}%04X")
      }
    }
  }

  // ---- idempotence: downstream validation recomputes and compares these ------------------

  test("title and person-name rules are idempotent on known compatibility traps") {
    Seq("Foo™ bar", "℃", "№ 5", "㎒", "Straße", "İstanbul").foreach { s =>
      val t = Normalization.title(s).orFail
      assertEquals(Normalization.title(t), Right(t), s)
    }
    assertEquals(Normalization.title("Foo™ bar"), Right("footm bar"))
    assertEquals(Normalization.personName("Foo™ bar"), Right("footm bar"))
  }

  test("title, person-name, and initials rules are idempotent for every Unicode code point") {
    validCodePoints.foreach { cp =>
      val s = "a" + new String(Character.toChars(cp)) + "b"
      val where = f"U+$cp%04X"
      val t = Normalization.title(s).orFail
      assertEquals(Normalization.title(t), Right(t), where)
      val n = Normalization.personName(s).orFail
      assertEquals(Normalization.personName(n), Right(n), where)
      val i = Normalization.personInitials(s).orFail
      assertEquals(Normalization.personInitials(i), Right(i), where)
    }
  }

  test("normalisation does not depend on the default locale") {
    val default = java.util.Locale.getDefault
    val turkish = java.util.Locale.forLanguageTag("tr-TR")
    val expected = (Normalization.personName("TITLE I"), Normalization.title("TITLE I"))
    try
      java.util.Locale.setDefault(turkish)
      assertEquals((Normalization.personName("TITLE I"), Normalization.title("TITLE I")), expected)
    finally java.util.Locale.setDefault(default)
    assertEquals(expected._1, Right("title i"))
  }

  // ---- OpenAlex -------------------------------------------------------------------------

  test("OpenAlex IDs: URL prefixes and case are normalised") {
    Seq(
      "W2741809807",
      "w2741809807",
      " W2741809807 ",
      "https://openalex.org/W2741809807",
      "http://openalex.org/W2741809807",
      "HTTPS://OPENALEX.ORG/w2741809807"
    ).foreach(s => assertEquals(Normalization.openAlex(s), Right("W2741809807"), s))
    assertEquals(Normalization.openAlex("https://openalex.org/A5023888391"), Right("A5023888391"))
  }

  test("OpenAlex IDs: other shapes are rejected") {
    Seq(
      "",
      "2741809807",
      "W",
      "WW1",
      "W1a",
      "https://openalex.org/fields/17",
      "https://example.org/W1",
      "conf/kdd"
    ).foreach { s =>
      assert(Normalization.openAlex(s).isLeft, s)
    }
    assert(Normalization.openAlex(null).isLeft)
  }

  test("the OpenAlex rule does not change the generic source-key rule or existing IDs") {
    assertEquals(SourceKey.of(SourceType.OpenAlex, "conf/kdd").map(_.key), Right("conf/kdd"))
    assertEquals(
      SourceKey.of(SourceType.OpenAlex, "https://openalex.org/W1").map(_.key),
      Right("https://openalex.org/W1")
    )
  }

  // ---- Semantic Scholar -----------------------------------------------------------------

  private val PaperSha = "649def34f8be52c8b66281af98ae884c09aef38b"
  private val CorpusId = "215416146"

  test("Semantic Scholar IDs: paper hashes and decimal IDs, with the known prefixes") {
    Seq(
      PaperSha,
      PaperSha.toUpperCase,
      s" $PaperSha ",
      s"https://www.semanticscholar.org/paper/Some-Title/$PaperSha",
      s"https://www.semanticscholar.org/paper/$PaperSha"
    ).foreach(s => assertEquals(Normalization.semanticScholar(s), Right(PaperSha), s))
    // Interpolated because checkVersionLedger reads a literal "a:b:<digit>" as an Ivy coordinate.
    Seq(
      CorpusId,
      s"CorpusID:$CorpusId",
      s"corpusid:$CorpusId",
      s"https://api.semanticscholar.org/CorpusID:$CorpusId",
      s"https://www.semanticscholar.org/author/Some-Name/$CorpusId"
    ).foreach(s => assertEquals(Normalization.semanticScholar(s), Right(CorpusId), s))
    assertEquals(
      Normalization.semanticScholar("https://api.semanticscholar.org/CorpusID:" + CorpusId),
      Right("215416146")
    )
  }

  test("Semantic Scholar IDs: other shapes are rejected") {
    Seq("", "abc", PaperSha.dropRight(1), PaperSha + "0", "0123", "-1", "12a").foreach { s =>
      assert(Normalization.semanticScholar(s).isLeft, s)
    }
    assert(Normalization.semanticScholar(null).isLeft)
  }

  // ---- identifier dispatch --------------------------------------------------------------

  test("every identifier type normalises through its own rule, idempotently") {
    val spellings = Map[IdentifierType, (String, String)](
      IdentifierType.Doi -> ("https://doi.org/10.5555/ABC", "10.5555/abc"),
      IdentifierType.Arxiv -> ("arXiv:2101.00001v2", "2101.00001"),
      IdentifierType.Orcid -> (s"https://orcid.org/$Orcid", Orcid),
      IdentifierType.OpenAlex -> ("https://openalex.org/w1", "W1"),
      IdentifierType.SemanticScholar -> ("CorpusID:7", "7"),
      IdentifierType.Ror -> ("https://ror.org/03YRM5C26", "03yrm5c26"),
      IdentifierType.RepositoryUrl -> ("HTTP://WWW.Example.org/Repo/", "https://example.org/Repo")
    )
    assertEquals(spellings.keySet, IdentifierType.all.toSet)
    spellings.foreach { case (t, (raw, normalised)) =>
      assertEquals(Normalization.identifier(t, raw), Right(normalised), t.wire)
      assertEquals(Normalization.identifier(t, normalised), Right(normalised), t.wire)
    }
  }
