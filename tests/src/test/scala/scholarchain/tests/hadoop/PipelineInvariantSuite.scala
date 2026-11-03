package scholarchain.tests.hadoop

import scholarchain.core.model.*
import scholarchain.hadoop.common.*

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Path}

/** Invariants across a run over all five datasets at once, with hostile records in each: determinism
  * across reruns, reducers, and splits; accounting against the input; contracts; provenance.
  */
class PipelineInvariantSuite extends AdversarialSuite:
  private val inputDir: Path = fresh("mixed-input")

  /** Records that are kept, with no tie for a dedupe winner. */
  private val dblpRecords = Seq(
    art("mix/1", authors = Seq("Ann Lee", "Bo Wu", "J&oacute;n M&uuml;ller")),
    art("mix/2", title = "On <i>x</i>.", extra = "<ee>https://doi.org/10.1000/Shared</ee>"),
    art("mix/3", title = "<![CDATA[A & B]]>", authors = Seq("Ann Lee")),
    art("mix/older", title = "Older.", mdate = "2001-01-01"),
    art("mix/older", title = "Newer.", mdate = "2021-01-01"),
    """<proceedings key="mix/p"><editor>Ed Itor</editor><title>Proc</title></proceedings>""",
    """<article key="mix/bad"><title>Wrong</titel></article>""",
    """<article key="mix/undefined"><title>&nope;</title><year>2020</year></article>""",
    """<article key="mix/no-year"><title>T.</title></article>""",
    """<www key="homepages/1"><author>H</author><title>Home Page</title></www>"""
  )

  private val dblpFile =
    write(
      inputDir,
      "dblp.xml",
      """<?xml version="1.0"?><!DOCTYPE dblp [<!ENTITY v "Venue">]>""" + dblp(dblpRecords*)
    )

  private val openAlexLines = Seq(
    """{"id":"https://openalex.org/W1","doi":"https://doi.org/10.1000/shared","title":"Shared","publication_year":2020,"authorships":[{"author":{"id":"https://openalex.org/A1","display_name":"Ann Lee","orcid":"https://orcid.org/0000-0002-1825-0097"},"institutions":[{"id":"https://openalex.org/I1","ror":"https://ror.org/03yrm5c26","display_name":"Uni"}]},{"author":{"display_name":null}},{"author":{"display_name":"Bo Wu"}}],"abstract_inverted_index":{"hello":[0],"world":[1]}}""",
    """{"id":"https://openalex.org/W2","title":"😀 Second","publication_year":2021,"authorships":[{"author":{"display_name":"José Müller"}}]}""",
    """{"id":"https://openalex.org/W3","title":"Dup A","publication_year":2020}""",
    """{"title":"no id","publication_year":2020}""",
    """{"id":"https://openalex.org/W4","publication_year":2020}""",
    """{"id":"https://openalex.org/W5","title":"T"}""",
    "not json"
  )

  private val crossrefLines = Seq(
    """{"DOI":"10.1000/SHARED","title":["Shared"],"issued":{"date-parts":[[2020]]},"author":[{"given":"Ann","family":"Lee"}]}""",
    """{"DOI":"10.1000/two","title":["Two"],"published":{"date-parts":[[2019]]}}""",
    """{"title":["no doi"]}""",
    """{"DOI":"10.1000/three","title":[],"issued":{"date-parts":[[2020]]}}"""
  )

  private val openCitationsLines = Seq(
    """{"oci":"1","citing":"doi:10.1000/shared omid:br/1","cited":"doi:10.1000/two"}""",
    """{"oci":"2","citing":"doi:10.1000/shared","cited":"doi:10.1000/SHARED"}""",
    """{"citing":"doi:10.1000/shared","cited":"doi:10.1000/two"}"""
  )

  private val rorLines = Seq(
    """{"id":"https://ror.org/03yrm5c26","names":[{"value":"Uni","types":["ror_display"]},{"value":"U","types":["acronym"]}],"status":"active"}""",
    """{"id":"bad","names":[{"value":"X","types":["ror_display"]}]}"""
  )

  private def jsonl(name: String, lines: Seq[String]): Path =
    write(inputDir, name, lines.mkString("\n") + "\n", UTF_8)

  private val inputs: Map[String, Seq[Path]] = Map(
    "dblp" -> Seq(dblpFile),
    "openalex" -> Seq(jsonl("openalex.jsonl", openAlexLines)),
    "crossref" -> Seq(jsonl("crossref.jsonl", crossrefLines)),
    "opencitations" -> Seq(jsonl("opencitations.jsonl", openCitationsLines)),
    "ror" -> Seq(jsonl("ror.jsonl", rorLines))
  )

  private lazy val mixed: Chain = chain(fresh("mixed"), inputs)

  test(
    "invariants: every job's accounting, contracts, counters, and sidecars hold on hostile input"
  ) {
    assertInvariants(mixed.results)
    assertEquals(
      mixed.results.map(_.stage).distinct,
      Seq(
        "J01-DblpExtract",
        "J02-SourceNormalize",
        "J03-ExactIdentifierIndex",
        "J04a-ExactClaimAttach",
        "J04b-ExactIdentifierJoin",
        "J05a-BlockMembers",
        "J05b-BlockingKey",
        "J06a-CandidatePairs",
        "J06b-CandidateJoin",
        "J07-PublicationTeam",
        "J08-CoauthorPairExpansion",
        "J09-GraphCandidateExport"
      )
    )
  }

  test("invariants: the raw inputs' record counts are what J01 and J02 report as INPUT") {
    assertEquals(
      Out.scholar(mixed("J01-DblpExtract"), Counters.Input),
      dblpRecords.size.toLong,
      "dblp"
    )
    Seq(
      "openalex" -> openAlexLines,
      "crossref" -> crossrefLines,
      "opencitations" -> openCitationsLines,
      "ror" -> rorLines
    ).foreach { (d, lines) =>
      assertEquals(
        Out.scholar(mixed("J02-SourceNormalize", d), Counters.Input),
        lines.size.toLong,
        d
      )
    }
  }

  test("invariants: every source line is a kept record or a record-level reject, by its own text") {
    val checks = Seq(
      ("openalex", openAlexLines, Set("W1", "W2", "W3", "W5")),
      ("crossref", crossrefLines, Set("10.1000/shared", "10.1000/two")),
      ("ror", rorLines, Set("03yrm5c26"))
    )
    checks.foreach { (dataset, lines, keptKeys) =>
      val r = mixed("J02-SourceNormalize", dataset)
      val refused = Out.rejects(r).filter(_.scope == "record").map(_.raw).toSet
      assertEquals(refused.size, lines.size - keptKeys.size, dataset)
      assert(refused.subsetOf(lines.toSet), dataset)
      val kept =
        if dataset == "ror" then
          Out.decoded[Institution](r, Outputs.Institutions).map(_.sourceInstitutionKey).toSet
        else Out.works(r).map(_.sourceWorkKey).toSet
      assertEquals(kept, keptKeys, dataset)
    }
  }

  test("invariants: a reject's source offset and URI locate its record in the input bytes") {
    val r = mixed("J01-DblpExtract")
    val bytes = Files.readAllBytes(dblpFile)
    val located = Out.rejects(r).filter(_.scope == "record")
    assert(located.nonEmpty)
    located.foreach { x =>
      assertEquals(x.sourceUri, scholarchain.hadoop.testsupport.LocalHadoop.uri(dblpFile))
      val at = new String(bytes, x.sourceOffset.toInt, x.raw.length, ISO_8859_1)
      assertEquals(at, x.raw, s"at offset ${x.sourceOffset}")
    }
    val oa = mixed("J02-SourceNormalize", "openalex")
    val oaBytes = Files.readAllBytes(inputs("openalex").head)
    Out.rejects(oa).filter(_.scope == "record").foreach { x =>
      val rawBytes = x.raw.getBytes(UTF_8)
      val at = java.util.Arrays.copyOfRange(
        oaBytes,
        x.sourceOffset.toInt,
        x.sourceOffset.toInt + rawBytes.length
      )
      assertEquals(new String(at, UTF_8), x.raw, s"at offset ${x.sourceOffset}")
    }
  }

  test(
    "invariants: a reject's checksum is of its raw text, and no field-level reject loses a record"
  ) {
    Seq("J01-DblpExtract", "J02-SourceNormalize").foreach { stage =>
      mixed.results.filter(_.stage == stage).foreach { r =>
        Out.rejects(r).foreach { x =>
          if !x.rawTruncated then
            assertEquals(x.rawSha256, "sha256:" + Digests.sha256Hex(x.raw), x.reason)
        }
      }
    }
    val openalex = mixed("J02-SourceNormalize", "openalex")
    assertEquals(Out.reasonCount(openalex, "missing-author-name"), 1L)
    assert(Out.works(openalex).exists(_.sourceWorkKey == "W1"), "the slot is lost, not the work")
  }

  test("invariants: embedded provenance states one record out, none rejected, and a known stage") {
    mixed.results.filter(_.stage == "J09-GraphCandidateExport").foreach { r =>
      val all =
        Out.decoded[WorkRecord](r, "work").map(_.provenance) ++
          Out.decoded[AuthorMention](r, "author-mention").map(_.provenance) ++
          Out.decoded[MentionTeamRecord](r, "team").map(_.provenance) ++
          Out.decoded[MentionPairCandidate](r, "pair-candidate").map(_.provenance)
      assert(all.nonEmpty)
      all.foreach { p =>
        assert(p.inputRecordCount >= 1L)
        assertEquals(p.outputRecordCount, 1L)
        assertEquals(p.rejectedRecordCount, 0L)
        assert(p.counters.isEmpty, "counters are run totals")
        assert(p.stage.startsWith("J0"), p.stage)
        assert(p.outputUris.forall(_.startsWith("file:///")), p.outputUris.toString)
      }
    }
  }

  test("invariants: two runs of the whole chain over hostile input give byte-identical trees") {
    val base = fresh("determinism")
    val first = chainChecksums(base, "one", inputs)
    val second = chainChecksums(base, "two", inputs)
    assert(first.keys.exists(_.contains("rejected/v1/part-r-")))
    assertEquals(second, first)
  }

  test("invariants: runs under 1 and 5 reducers state logically equal output, line for line") {
    val one = chain(fresh("reducers-1"), inputs, extra = Seq("--reducers", "1"))
    val five = chain(fresh("reducers-5"), inputs, extra = Seq("--reducers", "5"))
    assertInvariants(five.results)
    assertEquals(
      five.results.map(r => r.stage -> r.datasetId),
      one.results.map(r => r.stage -> r.datasetId)
    )
    val a = Out.logicalView(one.results)
    val b = Out.logicalView(five.results)
    assertEquals(b.keySet, a.keySet)
    a.keys.foreach(k => assertEquals(b(k), a(k), k.toString))
  }

  test(
    "invariants: hostile input split every 90 bytes gives byte-identical output to no splitting"
  ) {
    val base = fresh("split-independence")
    val whole = chainChecksums(base, "whole", inputs)
    val splitConf = splitting(base.resolve("split-conf"), 90L)
    val split = chainChecksums(base, "split", inputs, configuration = Some(splitConf))
    assertEquals(split, whole)
  }
