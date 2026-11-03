package scholarchain.tests.hadoop

import scholarchain.core.model.*
import scholarchain.core.ids.Normalization
import scholarchain.hadoop.common.*

import java.nio.charset.StandardCharsets.UTF_8

/** Duplicate and conflicting identifiers, within one source and across sources. */
class DuplicateIdSuite extends AdversarialSuite:
  private val Orcid = "0000-0002-1825-0097"
  private val OtherOrcid = "0000-0001-5109-3700"

  private def ee(link: String) = s"<ee>$link</ee>"

  test("duplicates: three versions in any file order keep the newest, and count the two others") {
    val versions = Seq(
      art("d/1", title = "Oldest.", mdate = "2001-01-01"),
      art("d/1", title = "Newest.", mdate = "2023-12-31"),
      art("d/1", title = "Middle.", mdate = "2010-06-15")
    )
    versions.permutations.zipWithIndex.foreach { (order, i) =>
      val base = fresh(s"order-$i")
      val r = j01(base, write(base, "in.xml", dblp(order*)))
      assertEquals(Out.scholar(r, Counters.Input), 3L, s"order $i")
      assertEquals(Out.scholar(r, Counters.Accepted), 1L, s"order $i")
      assertEquals(Out.scholar(r, Counters.Duplicate), 2L, s"order $i")
      assertEquals(Out.scholar(r, Counters.Rejected), 2L, s"order $i")
      assertEquals(Out.works(r).map(_.title), Vector("Newest."), s"order $i")
      assertEquals(Out.works(r).map(_.provenance.inputRecordCount), Vector(3L), s"order $i")
      assertEquals(Out.mentions(r).size, 1, s"order $i")
      assertEquals(
        Out.rejects(r).map(_.reason).distinct,
        Vector("duplicate-superseded"),
        s"order $i"
      )
    }
  }

  test("duplicates: versions in two input files meet, and each reject names its own file") {
    val base = fresh("two-files")
    val a = write(base, "a.xml", dblp(art("f/1", title = "Old.", mdate = "2001-01-01")))
    val b = write(base, "b.xml", dblp(art("f/1", title = "New.", mdate = "2020-01-01")))
    val c = chain(base, Map("dblp" -> Seq(a, b)))
    assertInvariants(c.results)
    val r = c("J01-DblpExtract")
    assertEquals(Out.works(r).map(_.title), Vector("New."))
    val rejected = Out.rejects(r)
    assertEquals(rejected.map(_.reason), Vector("duplicate-superseded"))
    assert(rejected.head.sourceUri.endsWith("/a.xml"), rejected.head.sourceUri)
  }

  test(
    "duplicates: a missing mdate loses to any date, and an invalid newest keeps the valid older"
  ) {
    val base = fresh("mdate-edges")
    val input = write(
      base,
      "in.xml",
      dblp(
        """<article key="e/1"><title>No Date.</title><year>2020</year></article>""",
        art("e/1", title = "Dated.", mdate = "1999-01-01"),
        art("e/2", title = "Old Valid.", mdate = "2001-01-01"),
        """<article mdate="2023-01-01" key="e/2"><year>2020</year></article>"""
      )
    )
    val r = j01(base, input)
    assertEquals(Out.scholar(r, Counters.Input), 4L)
    assertEquals(Out.scholar(r, Counters.Accepted), 2L)
    val titles = Out.works(r).map(w => w.sourceWorkKey -> w.title).toMap
    assertEquals(titles, Map("e/1" -> "Dated.", "e/2" -> "Old Valid."))
    assertEquals(
      Out.rejects(r).map(_.reason).sorted,
      Vector("duplicate-superseded", "missing-title")
    )
  }

  test("duplicates: equal mdate has one winner across reruns of the same configuration") {
    val base = fresh("equal-mdate-rerun")
    val input = write(
      base,
      "in.xml",
      dblp(
        art("q/1", title = "Alpha.", mdate = "2020-01-01"),
        art("q/1", title = "Beta.", mdate = "2020-01-01"),
        art("q/1", title = "Gamma.", mdate = "2020-01-01")
      )
    )
    val inputs = Map("dblp" -> Seq(input))
    val first = chainChecksums(base, "one", inputs)
    val second = chainChecksums(base, "two", inputs)
    assertEquals(second, first)
  }

  test("duplicates: the same record twice, byte for byte, is one record and one duplicate") {
    val base = fresh("identical")
    val record = art("i/1", authors = Seq("A B", "C D"))
    val c = chain(base, Map("dblp" -> Seq(write(base, "in.xml", dblp(record, record, record)))))
    assertInvariants(c.results)
    val r = c("J01-DblpExtract")
    assertEquals(Out.scholar(r, Counters.Accepted), 1L)
    assertEquals(Out.scholar(r, Counters.Duplicate), 2L)
    assertEquals(Out.mentions(r).size, 2, "no doubled mentions")
    assertEquals(Out.scholar(c("J08-CoauthorPairExpansion"), Counters.EmittedPair), 1L)
  }

  test("duplicates: every DOI spelling across dblp, OpenAlex, and Crossref is one work ID") {
    val doi = "10.1000/MiXeD.CaSe"
    val base = fresh("doi-spelling")
    val xml = write(
      base,
      "d.xml",
      dblp(
        art("doi/1", extra = ee(s"https://doi.org/$doi")),
        art("doi/2", extra = ee(s"HTTP://DX.DOI.ORG/${doi.toUpperCase}")),
        art("doi/3", extra = ee(s"doi:${doi.toLowerCase}"))
      )
    )
    val oa = write(
      base,
      "o.jsonl",
      Seq(
        s"""{"id":"W1","title":"T","publication_year":2020,"doi":"https://doi.org/$doi"}""",
        s"""{"id":"W2","title":"T","publication_year":2020,"doi":"  DOI:$doi  "}""",
        s"""{"id":"W3","title":"T","publication_year":2020,"doi":"http://dx.doi.org/$doi"}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val cr = write(
      base,
      "c.jsonl",
      s"""{"DOI":"$doi","title":["T"],"issued":{"date-parts":[[2020]]}}""" + "\n",
      UTF_8
    )
    val oc = write(
      base,
      "oc.jsonl",
      s"""{"oci":"1","citing":"doi:${doi.toUpperCase} omid:br/1","cited":"doi:10.1000/other"}""" +
        "\n",
      UTF_8
    )
    val c = chain(
      base,
      Map(
        "dblp" -> Seq(xml),
        "openalex" -> Seq(oa),
        "crossref" -> Seq(cr),
        "opencitations" -> Seq(oc)
      )
    )
    assertInvariants(c.results)
    val works =
      Out.works(c("J01-DblpExtract")) ++ Out.works(c("J02-SourceNormalize", "openalex")) ++
        Out.works(c("J02-SourceNormalize", "crossref"))
    assertEquals(works.size, 7)
    assertEquals(works.map(_.workId).distinct.size, 1)
    assertEquals(works.flatMap(_.doi).distinct, Vector(doi.toLowerCase))
    val matches = Out
      .decoded[ExactIdentifierMatch](c("J04b-ExactIdentifierJoin"), Outputs.ExactMatches)
      .filter(m => m.identifierType == IdentifierType.Doi && m.identifierValue == doi.toLowerCase)
    assertEquals(matches.size, 1)
    assertEquals(
      matches.head.members.map(_.source).toSet,
      Set(SourceType.Dblp, SourceType.OpenAlex, SourceType.Crossref, SourceType.OpenCitations)
    )
    assertEquals(matches.head.members.size, 8)
    val j09Works = Out.decoded[WorkRecord](c("J09-GraphCandidateExport"), "work")
    assertEquals(j09Works.size, 7, "J09 keeps one line per source record, not one per work ID")
    assert(
      Out.counter(c("J06a-CandidatePairs"), Counters.Detail, "PAIR_WITH_SAME_RECORD_ID") > 0,
      "pairs that share a stable ID are counted"
    )
  }

  test("duplicates: Crossref DOI case variants are one key; OpenAlex ID variants are one key") {
    val base = fresh("source-key-variants")
    val cr = write(
      base,
      "c.jsonl",
      Seq(
        """{"DOI":"10.1000/ABC","title":["One"],"issued":{"date-parts":[[2020]]}}""",
        """{"DOI":"10.1000/abc","title":["Two"],"issued":{"date-parts":[[2020]]}}""",
        """{"DOI":"https://doi.org/10.1000/Abc","title":["Three"],"issued":{"date-parts":[[2020]]}}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val oa = write(
      base,
      "o.jsonl",
      Seq(
        """{"id":"https://openalex.org/W5","title":"One","publication_year":2020}""",
        """{"id":"w5","title":"Two","publication_year":2020}""",
        """{"id":"HTTP://OPENALEX.ORG/W5","title":"Three","publication_year":2020}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("crossref" -> Seq(cr), "openalex" -> Seq(oa)))
    assertInvariants(c.results)
    Seq("crossref", "openalex").foreach { d =>
      val r = c("J02-SourceNormalize", d)
      assertEquals(Out.scholar(r, Counters.Input), 3L, d)
      assertEquals(Out.scholar(r, Counters.Accepted), 1L, d)
      assertEquals(Out.scholar(r, Counters.Duplicate), 2L, d)
      assertEquals(Out.works(r).size, 1, d)
      assertEquals(Out.works(r).head.provenance.inputRecordCount, 3L, d)
    }
  }

  test("duplicates: OpenCitations and ROR repeats are one row each, by OCI and by ROR ID") {
    val base = fresh("oc-ror")
    val oc = write(
      base,
      "oc.jsonl",
      Seq(
        """{"oci":"o1","citing":"doi:10.1000/a","cited":"doi:10.1000/b"}""",
        """{"oci":"o1","citing":"doi:10.1000/a","cited":"doi:10.1000/c"}""",
        """{"oci":"o2","citing":"doi:10.1000/a","cited":"doi:10.1000/b"}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val display = """"names":[{"value":"X","types":["ror_display"]}]"""
    val ror = write(
      base,
      "r.jsonl",
      Seq(
        s"""{"id":"https://ror.org/03yrm5c26",$display}""",
        s"""{"id":"03YRM5C26",$display}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("opencitations" -> Seq(oc), "ror" -> Seq(ror)))
    assertInvariants(c.results)
    val citations = c("J02-SourceNormalize", "opencitations")
    assertEquals(Out.scholar(citations, Counters.Input), 3L)
    assertEquals(Out.scholar(citations, Counters.Duplicate), 1L)
    assertEquals(Out.lines(citations, Outputs.Citations).size, 2)
    val edges = Out.decoded[GraphEdge](c("J09-GraphCandidateExport"), "citation")
    assertEquals(edges.map(_.edgeId).distinct.size, edges.size, "one export line per edge ID")
    val orgs = c("J02-SourceNormalize", "ror")
    assertEquals(Out.scholar(orgs, Counters.Duplicate), 1L)
    assertEquals(Out.lines(orgs, Outputs.Institutions).size, 1)
  }

  test("duplicates: one DOI with two arXiv IDs is a conflict, with every claim, and is counted") {
    val base = fresh("conflict-arxiv")
    val shared = "https://doi.org/10.1000/shared"
    val c = chain(
      base,
      Map(
        "dblp" -> Seq(
          write(
            base,
            "in.xml",
            dblp(
              art("cf/1", extra = ee(shared) + ee("https://arxiv.org/abs/2001.00001")),
              art("cf/2", extra = ee(shared) + ee("https://arxiv.org/abs/2001.00002")),
              art("cf/3", extra = ee(shared))
            )
          )
        )
      )
    )
    assertInvariants(c.results)
    val j04 = c("J04b-ExactIdentifierJoin")
    val matches = Out.decoded[ExactIdentifierMatch](j04, Outputs.ExactMatches)
    val doi = matches.find(_.identifierType == IdentifierType.Doi).get
    assertEquals(doi.outcome, ExactMatchOutcome.Conflict)
    assertEquals(doi.members.size, 3)
    assertEquals(
      doi.conflictingClaims.map(_.identifierValue).toSet,
      Set("2001.00001", "2001.00002")
    )
    assertEquals(Out.scholar(j04, Counters.Conflict), 1L)
    val raw = Out.lines(j04, Outputs.ExactMatches).mkString
    assert(!raw.contains("\"score\"") && !raw.contains("\"decision\""), "observation only")
  }

  test(
    "duplicates: a record's own two DOIs and two arXiv IDs are no conflict with a member of none"
  ) {
    val base = fresh("conflict-own")
    val c = chain(
      base,
      Map(
        "dblp" -> Seq(
          write(
            base,
            "in.xml",
            dblp(
              art(
                "own/1",
                extra = ee("https://doi.org/10.1000/first") + ee("https://doi.org/10.1000/second") +
                  ee("https://arxiv.org/abs/2001.00001") + ee("https://arxiv.org/abs/2001.00002")
              ),
              art("own/2", extra = ee("https://doi.org/10.1000/second")),
              art("own/3", extra = ee("https://doi.org/10.1000/first"))
            )
          )
        )
      )
    )
    assertInvariants(c.results)
    val r = c("J01-DblpExtract")
    val own = Out.works(r).find(_.sourceWorkKey == "own/1").get
    assertEquals(own.doi, Some("10.1000/first"), "the first DOI anchors the work")
    assertEquals(own.arxivId, Some("2001.00001"))
    val matches =
      Out.decoded[ExactIdentifierMatch](c("J04b-ExactIdentifierJoin"), Outputs.ExactMatches)
    val second = matches.find(_.identifierValue == "10.1000/second").get
    assertEquals(second.members.map(_.sourceKey).toSet, Set("own/1", "own/2"))
    assertEquals(second.outcome, ExactMatchOutcome.ExactMatch)
    assertEquals(second.conflictingClaims, Seq.empty)
    val first = matches.find(_.identifierValue == "10.1000/first").get
    assertEquals(first.members.map(_.sourceKey).toSet, Set("own/1", "own/3"))
    assertEquals(first.outcome, ExactMatchOutcome.ExactMatch, "own/3 holds no arXiv ID at all")
    assertEquals(first.conflictingClaims, Seq.empty)
    assertEquals(Out.scholar(c("J04b-ExactIdentifierJoin"), Counters.Conflict), 0L)
    val own1Entries = Out
      .decoded[ExactIdentifierEntry](c("J03-ExactIdentifierIndex"), Outputs.Entries)
      .filter(_.record.sourceKey == "own/1")
      .map(e => e.identifierType -> e.identifierValue)
      .toSet
    assertEquals(
      own1Entries,
      Set(
        IdentifierType.Doi -> "10.1000/first",
        IdentifierType.Doi -> "10.1000/second",
        IdentifierType.Arxiv -> "2001.00001",
        IdentifierType.Arxiv -> "2001.00002"
      ),
      "every value the record holds stays visible in the index, with no conflict reported"
    )
  }

  test("duplicates: disjoint arXiv sets conflict through a job, and overlapping sets do not") {
    def arxiv(id: String) = ee(s"https://arxiv.org/abs/$id")
    def doi(suffix: String) = ee(s"https://doi.org/10.1000/$suffix")
    val base = fresh("conflict-disjoint")
    val c = chain(
      base,
      Map(
        "dblp" -> Seq(
          write(
            base,
            "in.xml",
            dblp(
              art("dis/two", extra = doi("disjoint") + arxiv("2001.00001") + arxiv("2001.00002")),
              art("dis/other", extra = doi("disjoint") + arxiv("2001.00003")),
              art("dis/none", extra = doi("disjoint")),
              art("over/a", extra = doi("overlap") + arxiv("2002.00001") + arxiv("2002.00002")),
              art("over/b", extra = doi("overlap") + arxiv("2002.00002") + arxiv("2002.00003"))
            )
          )
        )
      )
    )
    assertInvariants(c.results)
    val j04 = c("J04b-ExactIdentifierJoin")
    val matches = Out.decoded[ExactIdentifierMatch](j04, Outputs.ExactMatches)

    val disjoint = matches.find(_.identifierValue == "10.1000/disjoint").get
    assertEquals(disjoint.outcome, ExactMatchOutcome.Conflict)
    assertEquals(
      disjoint.members.map(_.sourceKey).toSet,
      Set("dis/two", "dis/other", "dis/none"),
      "the member holding no value stays a member"
    )
    assertEquals(
      disjoint.conflictingClaims.map(k => k.record.sourceKey -> k.identifierValue).toSet,
      Set(
        "dis/two" -> "2001.00001",
        "dis/two" -> "2001.00002",
        "dis/other" -> "2001.00003"
      ),
      "every value of the disputed type, with each member's own"
    )

    val overlap = matches.find(_.identifierValue == "10.1000/overlap").get
    assertEquals(overlap.outcome, ExactMatchOutcome.ExactMatch, "2002.00002 is held by both")
    assertEquals(overlap.conflictingClaims, Seq.empty)

    assertEquals(Out.scholar(j04, Counters.Conflict), 1L, "only the disjoint DOI group")
    assertEquals(
      matches.count(_.outcome == ExactMatchOutcome.Conflict).toLong,
      Out.scholar(j04, Counters.Conflict)
    )
  }

  test("duplicates: one ORCID on differing OpenAlex authors, and one author with two ORCIDs") {
    val base = fresh("conflict-orcid")
    def authorship(id: String, orcid: String) =
      s"""{"author":{"id":"https://openalex.org/$id","display_name":"A B",""" +
        s""""orcid":"https://orcid.org/$orcid"}}"""
    val oa = write(
      base,
      "o.jsonl",
      Seq(
        s"""{"id":"W1","title":"T","publication_year":2020,"authorships":[${authorship(
            "A1",
            Orcid
          )}]}""",
        s"""{"id":"W2","title":"T","publication_year":2020,"authorships":[${authorship(
            "A2",
            Orcid
          )}]}""",
        s"""{"id":"W3","title":"T","publication_year":2020,"authorships":[${authorship(
            "A3",
            Orcid
          )}]}""",
        s"""{"id":"W4","title":"T","publication_year":2020,"authorships":[${authorship(
            "A3",
            OtherOrcid
          )}]}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(oa)))
    assertInvariants(c.results)
    val matches =
      Out.decoded[ExactIdentifierMatch](c("J04b-ExactIdentifierJoin"), Outputs.ExactMatches)
    val byOrcid = matches.find(_.identifierValue == Orcid).get
    assertEquals(byOrcid.outcome, ExactMatchOutcome.Conflict)
    assertEquals(byOrcid.members.size, 3)
    val byAuthor = matches.find(_.identifierValue == "A3").get
    assertEquals(byAuthor.outcome, ExactMatchOutcome.Conflict)
    assertEquals(byAuthor.conflictingClaims.map(_.identifierValue).toSet, Set(Orcid, OtherOrcid))
  }

  test("duplicates: unsupported DOI spellings never become a DOI, and leave a trace of the link") {
    val base = fresh("doi-unsupported")
    val spellings = Seq(
      "https://www.doi.org/10.1000/abc",
      "https://doi.org/10.1000%2Fabc",
      "https://doi.org/",
      "https://doi.org/10.1/abc"
    )
    val oa = write(
      base,
      "o.jsonl",
      spellings.zipWithIndex
        .map((s, i) => s"""{"id":"W$i","title":"T","publication_year":2020,"doi":"$s"}""")
        .mkString("\n") + "\n",
      UTF_8
    )
    val xml = write(
      base,
      "d.xml",
      dblp(spellings.zipWithIndex.map((s, i) => art(s"du/$i", extra = ee(s)))*)
    )
    val c = chain(base, Map("openalex" -> Seq(oa), "dblp" -> Seq(xml)))
    assertInvariants(c.results)
    val openalex = c("J02-SourceNormalize")
    assertEquals(Out.works(openalex).flatMap(_.doi), Vector.empty)
    assertEquals(Out.reasonCount(openalex, "invalid-identifier"), spellings.size.toLong)
    val dblpJob = c("J01-DblpExtract")
    assertEquals(Out.works(dblpJob).flatMap(_.doi), Vector.empty)
    val eeAttributes = Out
      .decoded[SourceAttributeRecord](dblpJob, Outputs.Attributes)
      .filter(_.scheme == "dblp-ee")
      .map(_.value)
    assertEquals(eeAttributes.toSet, spellings.toSet, "each link is still kept as an attribute")
  }

  test("duplicates: a mention's ORCID spelling variants normalise to one index entry") {
    val base = fresh("orcid-spelling")
    val xml = write(
      base,
      "d.xml",
      dblp(
        """<article key="o/1"><author orcid="https://orcid.org/0000-0002-1825-0097">A B</author><title>T.</title><year>2020</year></article>""",
        """<article key="o/2"><author orcid="HTTP://ORCID.ORG/0000-0002-1825-0097">A B</author><title>T.</title><year>2020</year></article>""",
        """<article key="o/3"><author orcid="0000-0002-1825-0097">A B</author><title>T.</title><year>2020</year></article>"""
      )
    )
    val c = chain(base, Map("dblp" -> Seq(xml)))
    assertInvariants(c.results)
    assertEquals(Normalization.orcid("HTTP://ORCID.ORG/" + Orcid), Right(Orcid))
    val matches =
      Out.decoded[ExactIdentifierMatch](c("J04b-ExactIdentifierJoin"), Outputs.ExactMatches)
    val m = matches.find(_.identifierType == IdentifierType.Orcid).get
    assertEquals(m.identifierValue, Orcid)
    assertEquals(m.members.size, 3)
    assertEquals(m.outcome, ExactMatchOutcome.ExactMatch)
  }
