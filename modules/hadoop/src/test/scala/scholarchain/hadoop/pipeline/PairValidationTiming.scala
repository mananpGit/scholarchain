package scholarchain.hadoop.pipeline

import scholarchain.core.ids.{SourceKey, StableIds, WorkAnchor}
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.hadoop.common.Outputs
import scholarchain.hadoop.dblp.DblpXmlInputFormat
import scholarchain.hadoop.jobs.*
import scholarchain.hadoop.team.PairExpansion
import scholarchain.hadoop.testsupport.{Fixtures, LocalHadoop}

import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.file.{Files, Paths}

/** Measures what core's per-pair validation costs. By hand, not a test:
  *
  * {{{
  * sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.PairValidationTiming"
  * }}}
  *
  * In one thread it times, for each team size: pairs built without validation (the baseline), built
  * through core's `create` as J08 does, the same with encoding, and encoding plus `Wire.decode` as
  * J09 does. It then runs J01, J07, and J08 for real through LocalJobRunner, with one team per job.
  * Scratch output is removed afterwards.
  */
object PairValidationTiming:
  private def seconds(start: Long): Double = (System.nanoTime() - start) / 1e9

  private def time(label: String, n: Long)(body: => Long): Unit =
    val start = System.nanoTime()
    val done = body
    val s = seconds(start)
    require(done == n, s"$label handled $done of $n pairs")
    println(f"[pair-timing] $label%-28s pairs=$n%-10d seconds=$s%9.2f us/pair=${s * 1e6 / n}%8.2f")

  private def teamOf(size: Int): MentionTeamRecord =
    val key = SourceKey.of(SourceType.Dblp, s"t/Team$size").toOption.get
    val members = (0 until size).map { i =>
      val name = s"Member Number$i"
      MentionTeamMember(StableIds.mentionId(key, i).toOption.get, i, name, None, Some(name))
    }
    MentionTeamRecord
      .create(
        StableIds.workId(WorkAnchor.Source(key)),
        SourceType.Dblp,
        key.key,
        Some(2020),
        members,
        Fixtures.provenance()
      )
      .fold(e => throw IllegalStateException(e.toString), identity)

  private def inProcess(size: Int): Unit =
    val team = teamOf(size)
    val n = PairExpansion.pairCount(size.toLong)
    val p = team.provenance.copy(inputRecordCount = size.toLong)
    val members = team.members.toIndexedSeq
    time(s"team $size unvalidated", n) {
      var c = 0L
      var i = 0
      while i < members.size do
        var j = i + 1
        while j < members.size do
          val left = MentionPairEnd.of(members(i))
          val right = MentionPairEnd.of(members(j))
          val pair = MentionPairCandidate(
            SchemaVersions.MentionPairCandidate.current,
            team.workId,
            team.source,
            team.sourceWorkKey,
            team.year,
            team.teamSize,
            left,
            right,
            MentionPairCandidate.sharesAuthorKey(left, right),
            true,
            p
          )
          if pair.teamSize == size then c += 1
          j += 1
        i += 1
      c
    }
    time(s"team $size create", n) {
      PairExpansion.expand(team, true, p).count(_.isRight).toLong
    }
    time(s"team $size create+encode", n) {
      PairExpansion
        .expand(team, true, p)
        .map(_.fold(e => throw IllegalStateException(e.toString), Wire.encode(_)))
        .count(_.nonEmpty)
        .toLong
    }
    time(s"team $size create+encode+decode", n) {
      PairExpansion
        .expand(team, true, p)
        .map(_.fold(e => throw IllegalStateException(e.toString), Wire.encode(_)))
        .count(line => Wire.decode[MentionPairCandidate](line).isRight)
        .toLong
    }

  private def realJob(size: Int): Unit =
    val base = Paths.get("target/pair-timing").toAbsolutePath.normalize.resolve(s"team-$size")
    LocalHadoop.deleteTree(base)
    Files.createDirectories(base)
    val input = base.resolve("team.xml")
    val authors = (0 until size).map(i => s"<author>Member Number$i</author>").mkString
    val xml =
      s"""<dblp><article mdate="2020-01-01" key="t/Team$size">$authors<title>Team.</title><year>2020</year></article></dblp>"""
    Files.write(input, xml.getBytes(ISO_8859_1))
    val manifest = Paths.get("../../datasets/dataset-manifest.yaml").toAbsolutePath.normalize
    val config = PipelineConfig
      .parse(
        Seq(
          "--output-root",
          LocalHadoop.uri(base.resolve("pipeline")),
          "--manifest",
          LocalHadoop.uri(manifest),
          "--git-commit",
          Fixtures.Commit,
          "--git-dirty",
          "true",
          "--input",
          s"dblp=${LocalHadoop.uri(input)}"
        )
      )
      .fold(m => throw IllegalArgumentException(m), identity)
    val info = ManifestInfo("timing", Fixtures.Manifest, Map("dblp" -> "dblp-2026-10-03"))
    val conf = LocalHadoop.conf(base.resolve("s"), sortMb = 200)
    conf.setInt("mapreduce.local.reduce.tasks.maximum", 1)
    conf.setFloat("mapreduce.reduce.shuffle.input.buffer.percent", 0.25f)
    val runner = new JobRunner(conf, config, info)
    val snap = "dblp-2026-10-03"
    val j01 = runner.run(
      JobSpec(
        "J01-DblpExtract",
        "dblp",
        snap,
        Seq(LocalHadoop.uri(input)),
        Nil,
        classOf[DblpXmlInputFormat],
        classOf[DblpExtractMapper],
        classOf[NormalizeReducer]
      )
    )
    val j07 = runner.run(
      JobSpec(
        "J07-PublicationTeam",
        "dblp",
        snap,
        Nil,
        Seq(JobInput(j01, Outputs.Works), JobInput(j01, Outputs.Mentions)),
        JobInputs.Text,
        classOf[WorkAndMentionsMapper],
        classOf[PublicationTeamReducer]
      )
    )
    val start = System.nanoTime()
    val j08 = runner.run(
      JobSpec(
        "J08-CoauthorPairExpansion",
        "dblp",
        snap,
        Nil,
        Seq(JobInput(j07, Outputs.Teams)),
        JobInputs.Text,
        classOf[PairExpansionMapper],
        classOf[PairExpansionReducer]
      )
    )
    val s = seconds(start)
    val emitted = j08.provenance.counters.find(_.name == "EMITTED_PAIR").fold(0L)(_.value)
    require(emitted == PairExpansion.pairCount(size.toLong), s"J08 emitted $emitted")
    println(f"[pair-timing] J08 real job team $size%-12d pairs=$emitted%-10d seconds=$s%9.2f")
    LocalHadoop.deleteTree(base)

  def main(args: Array[String]): Unit =
    val sizes = if args.isEmpty then Seq(62, 1000, 5000) else args.toSeq.map(_.toInt)
    // Warm up the JIT, so that the first size measured is not charged for it.
    inProcess(300)
    println("[pair-timing] warm-up above; measurements below")
    sizes.foreach(inProcess)
    sizes.foreach(realJob)
    println(s"[pair-timing] heap max bytes=${Runtime.getRuntime.maxMemory}")
    println("[pair-timing] done")
