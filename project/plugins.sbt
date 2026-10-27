// sbt plugins. Owner: build-engineer.
//
// Version-ledger gap: plugin versions are resolved by the meta-build before
// project/Versions.scala is compiled, so they cannot reference Versions.<key>.
// Each literal below is therefore a MIRROR of a key in project/Versions.scala
// (owned by dependency-updater). `sbt checkVersionLedger` (part of `sbt check`)
// fails if any mirror drifts from its ledger key, and fails on any plugin
// declaration that is not a registered mirror (VersionLedger.pluginMirrors).
// Comments are scanned too, so do not write plugin declarations in comments.
//   sbt-scalafmt -> Versions.sbtScalafmt
//   sbt-assembly -> Versions.sbtAssembly
// The same applies to project/build.properties (Versions.sbt) and the
// `version` line of .scalafmt.conf (Versions.scalafmt).

addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")
addSbtPlugin("com.eed3si9n" % "sbt-assembly" % "2.5.0")

// Built into sbt 1.4+, no version: enables dependencyTree / dependencyBrowseTree
// for dependency-updater's conflict and advisory reviews.
addDependencyTreePlugin
