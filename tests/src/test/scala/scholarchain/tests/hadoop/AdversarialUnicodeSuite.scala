package scholarchain.tests.hadoop

import scholarchain.core.ids.Normalization
import scholarchain.core.model.*
import scholarchain.hadoop.common.*
import scholarchain.hadoop.pipeline.JobResult

import java.nio.charset.StandardCharsets.UTF_8
import java.text.Normalizer

/** Unicode through real jobs: normalisation forms, marks, direction, astral characters, invisible
  * characters, controls, and names with nothing left once normalised.
  */
class AdversarialUnicodeSuite extends AdversarialSuite:
  private def nfd(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD)
  private def nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

  /** A JSON string with every non-ASCII UTF-16 unit escaped, so a lone surrogate can be written. */
  private def js(s: String): String =
    val out = new java.lang.StringBuilder("\"")
    s.foreach {
      case '"' => out.append("\\\"")
      case '\\' => out.append("\\\\")
      case c if c < 0x20 || c > 0x7e => out.append(f"\\u${c.toInt}%04x")
      case c => out.append(c)
    }
    out.append('"').toString

  private def openAlex(id: String, title: String, authors: Seq[String], year: Int = 2020): String =
    val authorships = authors
      .map(a => s"""{"author":{"display_name":${js(a)}}}""")
      .mkString(",")
    s"""{"id":"https://openalex.org/$id","title":${js(title)},"publication_year":$year,""" +
      s""""authorships":[$authorships]}"""

  private def blockKeys(r: JobResult): Vector[BlockingKeyRecord] =
    Out.decoded[BlockingKeyRecord](r, Outputs.BlockKeys)

  private def membersOf(r: JobResult, t: BlockingKeyType, value: String): Int =
    blockKeys(r).count(k => k.key.keyType == t && k.key.keyValue == value)

  test("unicode: NFC and NFD spellings of a name meet in one block, across dblp and OpenAlex") {
    val name = "José Müller Çelik"
    val base = fresh("nfc-nfd")
    val xml = dblp(
      art("nf/nfc", authors = Seq(nfc(name)), title = "One."),
      art("nf/nfd", authors = Seq(nfd(name)), title = "Two.")
    )
    val dblpInput = write(base, "d.xml", xml, UTF_8)
    val oa = write(
      base,
      "o.jsonl",
      Seq(
        openAlex("W1", "Three.", Seq(nfc(name))),
        openAlex("W2", "Four.", Seq(nfd(name)))
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(
      base,
      Map("dblp" -> Seq(dblpInput), "openalex" -> Seq(oa)),
      extra = Seq("--dblp-encoding", "UTF-8")
    )
    assertInvariants(c.results)
    val raw = Out.mentions(c("J01-DblpExtract")) ++ Out.mentions(c("J02-SourceNormalize"))
    assertEquals(raw.map(_.rawName).distinct, Vector(nfc(name)), "stored as NFC")
    assertEquals(
      membersOf(c("J05b-BlockingKey"), BlockingKeyType.NormalizedName, "jose muller celik"),
      4
    )
    assert(
      Out
        .decoded[MatchCandidate](c("J06b-CandidateJoin"), Outputs.Candidates)
        .exists(_.categoricalFeatures.get("source_pair").contains("dblp+openalex")),
      "the block produced a cross-source candidate"
    )
  }

  test("unicode: a dblp key in NFC and in NFD is one key, so the two records are duplicates") {
    val base = fresh("nfd-key")
    val input = write(
      base,
      "in.xml",
      dblp(art(nfc("conf/é/1"), mdate = "2021-01-01"), art(nfd("conf/é/1"), mdate = "2020-01-01")),
      UTF_8
    )
    val r = j01(base, input, extra = Seq("--dblp-encoding", "UTF-8"))
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    assertEquals(Out.scholar(r, Counters.Accepted), 1L)
    assertEquals(Out.scholar(r, Counters.Duplicate), 1L)
    assertEquals(Out.works(r).map(_.sourceWorkKey), Vector(nfc("conf/é/1")))
  }

  test(
    "unicode: stacked combining marks fold away, and a name of only marks gives no blocking key"
  ) {
    val zalgo = "Z̵̡a̴̢l̶g̷̀́̂o̸ Leȩ́"
    val base = fresh("marks")
    val input = write(
      base,
      "in.jsonl",
      Seq(
        openAlex("W1", "Zalgo One.", Seq(zalgo, "Plain Author")),
        openAlex("W2", "Zalgo Two.", Seq("Zalgo Lee")),
        openAlex("W3", "Marks Only.", Seq("́̂̃"))
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    assertEquals(membersOf(c("J05b-BlockingKey"), BlockingKeyType.NormalizedName, "zalgo lee"), 2)
    val j05 = c("J05b-BlockingKey")
    assertEquals(Out.reasonCount(j05, "missing-key"), 1L, "the marks-only mention is reported")
    assertEquals(Out.scholar(j05, Counters.RejectedField), 1L)
  }

  test("unicode: right-to-left names and titles keep their text, with direction marks ignored") {
    val base = fresh("rtl")
    val arabic = "أحمد علي"
    val hebrew = "דוד כהן"
    val input = write(
      base,
      "in.jsonl",
      Seq(
        openAlex("W1", "مرحبا שלום.", Seq(arabic)),
        openAlex("W2", "Second.", Seq("‏" + arabic + "‎")),
        openAlex("W3", "Third.", Seq("‫" + hebrew + "‬", hebrew))
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    val j05 = c("J05b-BlockingKey")
    val arabicKey = Normalization.personName(arabic).toOption.get
    val hebrewKey = Normalization.personName(hebrew).toOption.get
    assertEquals(membersOf(j05, BlockingKeyType.NormalizedName, arabicKey), 2)
    assertEquals(membersOf(j05, BlockingKeyType.NormalizedName, hebrewKey), 2)
    val w1 = Out.works(c("J02-SourceNormalize")).find(_.sourceWorkKey == "W1").get
    assertEquals(w1.title, "مرحبا שלום.")
    assert(w1.normalizedTitle.nonEmpty)
  }

  test("unicode: surrogate pairs and emoji survive whole, and an emoji-only title rejects") {
    val base = fresh("astral")
    val input = write(
      base,
      "in.jsonl",
      Seq(
        openAlex("W1", "Deep 😀 learning 𠮷", Seq("😀 Lee", "𠮷田 太郎")),
        openAlex("W2", "😀😀😀", Seq("A B")),
        openAlex("W3", "𝐁𝐨𝐥𝐝 Math", Seq("𝐖𝐞𝐢 Ｗａｎｇ")),
        openAlex("W4", "Plain", Seq("Wei Wang"))
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    val j02 = c("J02-SourceNormalize")
    val works = Out.works(j02).map(w => w.sourceWorkKey -> w).toMap
    assertEquals(works("W1").title, "Deep 😀 learning 𠮷")
    assertEquals(works("W1").normalizedTitle, "deep learning 𠮷")
    assertEquals(works("W3").normalizedTitle, "bold math")
    assertEquals(
      Out.mentions(j02).filter(_.sourceWorkKey == "W1").sortBy(_.position).map(_.rawName),
      Vector("😀 Lee", "𠮷田 太郎")
    )
    assertEquals(Out.rejects(j02).map(_.reason), Vector("invalid-title"))
    val j05 = c("J05b-BlockingKey")
    assertEquals(membersOf(j05, BlockingKeyType.NormalizedName, "𠮷田 太郎"), 1)
    assertEquals(membersOf(j05, BlockingKeyType.NormalizedName, "lee"), 1)
    assertEquals(membersOf(j05, BlockingKeyType.NormalizedName, "wei wang"), 2)
  }

  test(
    "unicode: leading and trailing zero-width characters and a BOM do not change a name's block"
  ) {
    val base = fresh("zero-width-edges")
    val input = write(
      base,
      "in.jsonl",
      Seq(
        openAlex("W1", "One.", Seq("​Ann Lee")),
        openAlex("W2", "Two.", Seq("Ann Lee‍")),
        openAlex("W3", "Three.", Seq("﻿Ann Lee⁠")),
        openAlex("W4", "Four.", Seq("Ann Lee"))
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    assertEquals(membersOf(c("J05b-BlockingKey"), BlockingKeyType.NormalizedName, "ann lee"), 4)
  }

  test("unicode: XML character references to control and non-characters reject, alone") {
    val base = fresh("xml-control")
    val input = write(
      base,
      "in.xml",
      dblp(
        art("cc/nul", title = "A&#0;B."),
        art("cc/soh", title = "A&#1;B."),
        art("cc/esc", authors = Seq("A&#x1B;B")),
        art("cc/surrogate", title = "A&#xD83D;B."),
        art("cc/fffe", title = "A&#xFFFE;B."),
        art("cc/toolarge", title = "A&#x110000;B."),
        art("cc/raw", title = "A\u0001B."),
        art("cc/ok", title = "A&#x1F600;B&#9;C.")
      )
    )
    val r = j01(base, input)
    assertEquals(Out.scholar(r, Counters.Input), 8L)
    assertEquals(Out.scholar(r, Counters.Accepted), 1L)
    assertEquals(Out.rejects(r).map(_.reason), Vector.fill(7)("malformed-xml"))
    assertEquals(Out.works(r).map(_.title), Vector("A😀B C."))
  }

  test(
    "unicode: control characters in JSON text do not stop a job, and every record is accounted"
  ) {
    val base = fresh("json-control")
    val input = write(
      base,
      "in.jsonl",
      Seq(
        openAlex("W1", "Title\u0001With\u0007Controls", Seq("A\u0001B", "C\u0000D")),
        openAlex("W2", "Title\u0000With NUL", Seq("E\u007fF")),
        openAlex("W3", "\u0000\u0001\u0002", Seq("G H")),
        openAlex("W4", "Clean", Seq("\u0000\u0001"))
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    val j02 = c("J02-SourceNormalize")
    assertEquals(Out.scholar(j02, Counters.Input), 4L)
    assertEquals(Out.reasonCount(j02, "invalid-title"), 1L)
    assertEquals(Out.scholar(j02, Counters.Accepted), 3L)
  }

  test("unicode: names with nothing left once normalised stay visible and leave the rest working") {
    val noLetters = Seq("---", "...", "1234", "​", " ", "́", "😀", "⁠﻿")
    val base = fresh("empty-names")
    val works = noLetters.zipWithIndex.map { (n, i) =>
      openAlex(s"W${100 + i}", s"Team $i.", Seq(n, s"Real Person$i"))
    }
    val input = write(base, "in.jsonl", works.mkString("\n") + "\n", UTF_8)
    val xml = write(
      base,
      "d.xml",
      dblp(
        art("empty/nbsp", authors = Seq("&nbsp;", "Real One")),
        art("empty/punct", authors = Seq("---", "Real Two")),
        art("empty/digits", authors = Seq("1234", "Real Three"))
      )
    )
    val c = chain(base, Map("openalex" -> Seq(input), "dblp" -> Seq(xml)))
    assertInvariants(c.results)
    val j05 = c("J05b-BlockingKey")
    assertEquals(
      Out.reasonCount(j05, "missing-key"),
      (noLetters.size + 3).toLong,
      "each name with no letters is reported by J05b, not dropped silently"
    )
    assertEquals(Out.works(c("J02-SourceNormalize")).size, noLetters.size)
    assertEquals(Out.works(c("J01-DblpExtract")).size, 3)
    assertEquals(
      Out.scholar(c("J08-CoauthorPairExpansion", "openalex"), Counters.EmittedPair),
      noLetters.size.toLong
    )
  }

  test("unicode: compatibility forms, capital I with a dot, and fullwidth names meet their ASCII") {
    val base = fresh("compat")
    val input = write(
      base,
      "in.jsonl",
      Seq(
        openAlex("W1", "One.", Seq("Ｗｅｉ Ｗａｎｇ")),
        openAlex("W2", "Two.", Seq("WEI WANG")),
        openAlex("W3", "Three.", Seq("Wei Wang")),
        openAlex("W4", "Four.", Seq("Wei　 Wang")),
        openAlex("W5", "Five.", Seq("İpek Yılmaz")),
        openAlex("W6", "Six.", Seq("Ipek Yılmaz"))
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    val j05 = c("J05b-BlockingKey")
    assertEquals(membersOf(j05, BlockingKeyType.NormalizedName, "wei wang"), 4)
    assertEquals(membersOf(j05, BlockingKeyType.NormalizedName, "ipek yılmaz"), 2)
  }
