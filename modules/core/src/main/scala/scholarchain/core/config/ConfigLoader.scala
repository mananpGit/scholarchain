package scholarchain.core.config

import com.typesafe.config.{
  Config,
  ConfigException,
  ConfigFactory,
  ConfigParseOptions,
  ConfigResolveOptions
}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Typed configuration errors. */
enum ConfigError:
  case UnsupportedConfigVersion(origin: String, found: Option[Int], supported: List[Int])
  case MissingKey(path: String)
  case WrongType(path: String, expected: String)
  case UnresolvedPlaceholder(path: String)
  case InvalidValue(path: String, reason: String)
  case ExternalFileUnreadable(path: String, reason: String)
  case ParseFailure(origin: String, message: String)

  /** A key or environment variable that the contract no longer declares was set. `origin` is the
    * external file path or "environment variables"; `key` is the HOCON path or variable name.
    */
  case RemovedKey(origin: String, key: String, replacement: String)

/** Merges the configuration layers with an explicit, documented precedence.
  *
  * Precedence, highest first:
  *   1. environment variables declared in [[ConfigKeys]] (blank values are treated as unset);
  *   2. the external, versioned HOCON file at `SCHOLARCHAIN_CONFIG_FILE` (environment), else at
  *      `scholarchain.config-file` (reference.conf, empty by default). The file must declare a
  *      supported `scholarchain.config-version`;
  *   3. `reference.conf` (placeholders only).
  *
  * JVM system properties are deliberately not a layer. The loader performs no I/O itself: the
  * caller passes the environment and a function that reads the external file, which keeps core
  * free of I/O and makes precedence testable.
  */
object ConfigLoader:
  val SupportedConfigVersions: Set[Int] = Set(1)
  val Placeholder: String = "CHANGE_ME"
  val ConfigFileEnvVar: String = "SCHOLARCHAIN_CONFIG_FILE"
  val VersionPath: String = "scholarchain.config-version"
  val ConfigFilePath: String = "scholarchain.config-file"

  /** Keys removed from the contract (Phase 7, 2026-11-17), with their replacements. An external
    * file that still sets one is rejected with [[ConfigError.RemovedKey]] instead of having the
    * value silently ignored. `config-version` is not bumped, so v1 files that never used these keys
    * keep loading unchanged.
    */
  val RemovedKeys: Map[String, String] = Map(
    "scholarchain.storage.raw-bucket" ->
      "scholarchain.storage.s3.bucket with scholarchain.storage.s3.prefixes.raw",
    "scholarchain.storage.curated-bucket" ->
      "scholarchain.storage.s3.bucket with scholarchain.storage.s3.prefixes.curated",
    "scholarchain.storage.neptune-endpoint" -> "scholarchain.storage.neptune.endpoint",
    "scholarchain.storage.dynamodb-table" ->
      "scholarchain.storage.dynamodb.tables.<table> (one key per table)",
    "scholarchain.storage.vector-bucket" -> "scholarchain.storage.s3-vectors.bucket",
    "scholarchain.storage.vector-index" ->
      "scholarchain.storage.s3-vectors.indexes.<document-type> (one key per document type)",
    "scholarchain.rag.embedding-model-id" -> "scholarchain.rag.embedding.model-id"
  )

  /** Environment variables of removed keys that no declared key reuses. A set one would otherwise
    * be ignored, because the environment layer reads only declared variables.
    * (`SCHOLARCHAIN_NEPTUNE_ENDPOINT` and `SCHOLARCHAIN_EMBEDDING_MODEL_ID` are still declared, by
    * the replacement keys.)
    */
  val RemovedEnvVars: Map[String, String] = Map(
    "SCHOLARCHAIN_RAW_BUCKET" -> "SCHOLARCHAIN_S3_BUCKET with SCHOLARCHAIN_S3_PREFIX_RAW",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "SCHOLARCHAIN_S3_BUCKET with SCHOLARCHAIN_S3_PREFIX_CURATED",
    "SCHOLARCHAIN_DYNAMODB_TABLE" -> "SCHOLARCHAIN_DYNAMODB_TABLE_<TABLE> (one per table)",
    "SCHOLARCHAIN_VECTOR_BUCKET" -> "SCHOLARCHAIN_S3_VECTORS_BUCKET",
    "SCHOLARCHAIN_VECTOR_INDEX" ->
      "SCHOLARCHAIN_S3_VECTORS_INDEX_<DOCUMENT_TYPE> (one per document type)"
  )

  private def removedInFile(origin: String, c: Config): List[ConfigError] =
    RemovedKeys.toList.sorted.collect {
      case (key, replacement) if setIn(c, key) =>
        ConfigError.RemovedKey(origin, key, replacement)
    }

  /** True if the file sets `key`, including to null. A non-object parent counts as unset. */
  private def setIn(c: Config, key: String): Boolean =
    try c.hasPathOrNull(key)
    catch case _: ConfigException => false

  private def removedInEnv(env: Map[String, String]): List[ConfigError] =
    RemovedEnvVars.toList.sorted.collect {
      case (name, replacement) if env.get(name).exists(!_.isBlank) =>
        ConfigError.RemovedKey("environment variables", name, replacement)
    }

  /** The unresolved `reference.conf` layer from the classpath. */
  def referenceConfig(): Config =
    ConfigFactory.parseResources(getClass.getClassLoader, "reference.conf")

  /** Parses HOCON text without resolving it. */
  def parse(origin: String, text: String): Either[ConfigError, Config] =
    try
      Right(
        ConfigFactory.parseString(text, ConfigParseOptions.defaults().setOriginDescription(origin))
      )
    catch case e: ConfigException => Left(ConfigError.ParseFailure(origin, e.getMessage))

  /** The environment layer: one entry per declared key whose variable is set and non-blank. A
    * [[ConfigKeyType.TextList]] variable is a comma-separated list: it is split on `,`, each item
    * stripped, and empty items dropped (so `"A, B,"` is `["A", "B"]`, and `","` is an empty list).
    */
  def environmentLayer(env: Map[String, String]): Config =
    val entries: Seq[(String, AnyRef)] = ConfigKeys.all.flatMap { k =>
      env.get(k.envVar).filterNot(_.isBlank).map { v =>
        val value: AnyRef =
          if k.valueType == ConfigKeyType.TextList then
            v.split(',').toList.map(_.strip()).filter(_.nonEmpty).asJava
          else v.strip()
        k.path -> value
      }
    }
    ConfigFactory.parseMap(entries.toMap.asJava, "environment variables")

  /** Merges and resolves the layers and checks `scholarchain.config-version`.
    *
    * @param env
    *   the process environment (pass `sys.env` at the application edge)
    * @param readFile
    *   reads the external file at a path, returning its text or an error message
    */
  def load(
      env: Map[String, String],
      readFile: String => Either[String, String],
      reference: Config = referenceConfig()
  ): Either[List[ConfigError], Config] =
    val envLayer = environmentLayer(env)
    val filePath = env
      .get(ConfigFileEnvVar)
      .filterNot(_.isBlank)
      .orElse(
        Option
          .when(reference.hasPath(ConfigFilePath))(reference.getString(ConfigFilePath))
          .filterNot(_.isBlank)
      )
    val external: Either[List[ConfigError], Option[Config]] = filePath match
      case None => Right(None)
      case Some(path) =>
        for
          text <- readFile(path).left.map(r => List(ConfigError.ExternalFileUnreadable(path, r)))
          cfg <- parse(path, text).left.map(List(_))
          _ <- checkVersion(path, cfg).left.map(List(_))
          _ <- removedInFile(path, cfg) match
            case Nil => Right(())
            case errors => Left(errors)
        yield Some(cfg)
    for
      _ <- removedInEnv(env) match
        case Nil => Right(())
        case errors => Left(errors)
      ext <- external
      merged <- resolve(ext.fold(envLayer)(envLayer.withFallback).withFallback(reference))
      _ <- checkVersion("merged configuration", merged).left.map(List(_))
    yield merged

  /** Convenience: [[load]] followed by the full typed contract. */
  def loadAll(
      env: Map[String, String],
      readFile: String => Either[String, String],
      reference: Config = referenceConfig()
  ): Either[List[ConfigError], ScholarChainConfig] =
    load(env, readFile, reference).flatMap(ScholarChainConfig.from)

  private def resolve(c: Config): Either[List[ConfigError], Config] =
    // noSystem: the process environment reaches configuration only through the declared keys,
    // so `${?VAR}` substitutions in files are not resolved from the real environment.
    try Right(c.resolve(ConfigResolveOptions.noSystem()))
    catch case e: ConfigException => Left(List(ConfigError.ParseFailure("resolve", e.getMessage)))

  private def checkVersion(origin: String, c: Config): Either[ConfigError, Int] =
    val supported = SupportedConfigVersions.toList.sorted
    if !c.hasPath(VersionPath) then
      Left(ConfigError.UnsupportedConfigVersion(origin, None, supported))
    else
      val found =
        try Some(c.getInt(VersionPath))
        catch case NonFatal(_) => None
      found match
        case Some(v) if SupportedConfigVersions(v) => Right(v)
        case other => Left(ConfigError.UnsupportedConfigVersion(origin, other, supported))
