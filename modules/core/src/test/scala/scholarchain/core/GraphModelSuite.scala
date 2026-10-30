package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Node types, edge-type endpoints, and graph-edge properties. */
class GraphModelSuite extends munit.FunSuite:
  import Fixtures.*

  private def assertRejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  private def edge(t: EdgeType, from: StableRef, to: StableRef): GraphEdge =
    GraphEdge(
      SchemaVersions.GraphEdge.current,
      StableIds.edgeId(t, from, to).orFail,
      from,
      t,
      to,
      None,
      None,
      None,
      Map.empty,
      provenance
    )

  private def node(t: NodeType, id: StableRef): GraphNode =
    GraphNode(SchemaVersions.GraphNode.current, id, t, "label", Nil, provenance)

  test("new node types use their own ID kinds") {
    assertEquals(NodeType.AuthorMention.idKind, IdKind.Mention)
    assertEquals(NodeType.TextChunk.idKind, IdKind.Chunk)
    assertEquals(NodeType.DatasetSnapshot.idKind, IdKind.Snapshot)
    Seq(
      node(NodeType.AuthorMention, m0.asRef),
      node(NodeType.TextChunk, abstractChunk.asRef),
      node(NodeType.DatasetSnapshot, dblpSnapshot.asRef)
    ).foreach { n =>
      assertEquals(Wire.validate(n), Right(n))
      assertEquals(Wire.decode[GraphNode](Wire.encode(n)), Right(n))
    }
    assertRejects(Wire.validate(node(NodeType.TextChunk, w1.asRef))) {
      case CoreError.MalformedId("chk", _, _) => true
    }
  }

  test("RESOLVES_TO connects an author mention to a researcher") {
    val e = edge(EdgeType.ResolvesTo, m0.asRef, r1.asRef)
    assertEquals(Wire.validate(e), Right(e))
    assertRejects(Wire.validate(edge(EdgeType.ResolvesTo, r1.asRef, m0.asRef))) {
      case CoreError.InvalidField("edgeType", _) => true
    }
  }

  test("DERIVED_FROM: chunk -> work or researcher; work or mention -> dataset snapshot") {
    Seq(
      abstractChunk.asRef -> w1.asRef,
      profileChunk.asRef -> r1.asRef,
      w1.asRef -> dblpSnapshot.asRef,
      m0.asRef -> dblpSnapshot.asRef
    ).foreach { (f, t) =>
      val e = edge(EdgeType.DerivedFrom, f, t)
      assertEquals(Wire.validate(e), Right(e))
    }
    assertRejects(Wire.validate(edge(EdgeType.DerivedFrom, w1.asRef, citedWork.asRef))) {
      case CoreError.InvalidField("edgeType", _) => true
    }
  }

  private def staticEdge(t: EdgeType, from: StableRef, to: StableRef): GraphEdge =
    edge(t, from, to).copy(provenance = graphProvenance)

  test("SUPPORTED_BY allows exactly the documented static (source, target) node types") {
    val expected = Set(
      NodeType.Researcher -> NodeType.Work,
      NodeType.Researcher -> NodeType.TextChunk,
      NodeType.Work -> NodeType.TextChunk,
      NodeType.AuthorMention -> NodeType.Work,
      NodeType.AuthorMention -> NodeType.TextChunk,
      NodeType.Venue -> NodeType.Work,
      NodeType.Venue -> NodeType.TextChunk,
      NodeType.Institution -> NodeType.Work,
      NodeType.Institution -> NodeType.TextChunk,
      NodeType.Topic -> NodeType.Work,
      NodeType.Topic -> NodeType.TextChunk
    )
    assertEquals(EdgeType.SupportedBy.endpoints, expected.map((f, t) => f.idKind -> t.idKind))
  }

  test("SUPPORTED_BY: a coauthor edge's endpoint researcher is grounded by a supporting work") {
    // w2019 is one of coauthorEdge's supporting works; both researchers of the edge are graph
    // nodes, and the edge carries the graph-build stage's provenance, not the parse stage's.
    assert(supportingWorks.map(_.workId).contains(w2019))
    Seq(coauthorEdge.pair.low, coauthorEdge.pair.high).foreach { r =>
      val e = staticEdge(EdgeType.SupportedBy, r.asRef, w2019.asRef)
      assertEquals(Wire.validate(e), Right(e))
      assertEquals(e.provenance.stage, "spark-build-graph")
      assertEquals(Wire.decode[GraphEdge](Wire.encode(e)), Right(e))
    }
  }

  test("SUPPORTED_BY: static nodes grounded by a work or a text chunk") {
    Seq(
      r1.asRef -> profileChunk.asRef,
      w1.asRef -> abstractChunk.asRef,
      m0.asRef -> w1.asRef,
      m0.asRef -> abstractChunk.asRef,
      venue.venueId.asRef -> w1.asRef,
      institution.institutionId.asRef -> w1.asRef,
      topic.topicId.asRef -> abstractChunk.asRef
    ).foreach { (f, t) =>
      val e = staticEdge(EdgeType.SupportedBy, f, t)
      assertEquals(Wire.validate(e), Right(e), s"$f -> $t")
    }
  }

  test("SUPPORTED_BY rejects runtime claim and evidence endpoints in either position") {
    val runtime = Seq(claim.claimId.asRef, textEvidence.evidenceId.asRef, bundle.bundleId.asRef)
    val static = Seq(abstractChunk.asRef, w1.asRef, r1.asRef)
    for
      rt <- runtime
      st <- static
      (f, t) <- Seq(rt -> st, st -> rt)
    do
      assertRejects(Wire.validate(staticEdge(EdgeType.SupportedBy, f, t))) {
        case CoreError.InvalidField("edgeType", _) => true
      }
  }

  test("SUPPORTED_BY rejects lineage and citation shapes owned by other edge types") {
    Seq(
      abstractChunk.asRef -> w1.asRef, // DERIVED_FROM
      w1.asRef -> dblpSnapshot.asRef, // DERIVED_FROM
      dblpSnapshot.asRef -> w1.asRef,
      w1.asRef -> citedWork.asRef // CITES
    ).foreach { (f, t) =>
      assertRejects(Wire.validate(staticEdge(EdgeType.SupportedBy, f, t))) {
        case CoreError.InvalidField("edgeType", _) => true
      }
    }
  }

  test("every edge-type endpoint is the ID kind of a graph node type") {
    val nodeKinds = NodeType.all.map(_.idKind).toSet
    EdgeType.all.foreach { t =>
      t.endpoints.foreach { (f, to) =>
        assert(nodeKinds.contains(f), s"${t.wire} starts from non-node kind ${f.prefix}:")
        assert(nodeKinds.contains(to), s"${t.wire} ends at non-node kind ${to.prefix}:")
      }
    }
  }

  test("only COAUTHORED_WITH is windowed and undirected") {
    assertEquals(EdgeType.all.filter(_.windowed), Seq(EdgeType.CoauthoredWith))
    assertEquals(EdgeType.all.filterNot(_.directed), Seq(EdgeType.CoauthoredWith))
  }

  test("an unwindowed edge with a window or policy version is rejected") {
    assertRejects(Wire.validate(graphEdge.copy(window = Some(window)))) {
      case CoreError.InvalidField("window", _) => true
    }
    assertRejects(Wire.validate(graphEdge.copy(policyVersion = Some(CoauthorPolicy)))) {
      case CoreError.InvalidField("window", _) => true
    }
  }

  test("properties are written with keys in ascending order regardless of insertion order") {
    val props = (1 to 10).map(i => s"k${(10 - i).toString}" -> s"v$i").toMap
    val e = graphEdge.copy(properties = props)
    val keys = ujson.read(Wire.encode(e))("properties").obj.keys.toSeq
    assertEquals(keys, props.keys.toSeq.sorted)
    assertEquals(Wire.decode[GraphEdge](Wire.encode(e)), Right(e))
  }

  test("property keys must be tokens and values must be JSON strings") {
    assertRejects(Wire.validate(graphEdge.copy(properties = Map(" " -> "x")))) {
      case CoreError.InvalidField("properties.key", _) => true
    }
    val v = ujson.read(Wire.encode(graphEdge.copy(properties = Map("a" -> "1"))))
    v("properties")("a") = 1
    assertRejects(Wire.decode[GraphEdge](v.render())) { case CoreError.InvalidField("a", _) =>
      true
    }
  }
