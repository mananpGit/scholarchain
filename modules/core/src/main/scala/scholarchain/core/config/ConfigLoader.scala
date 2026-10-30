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

  /** The environment layer: one entry per declared key whose variable is set and non-blank. */
  def environmentLayer(env: Map[String, String]): Config =
    val entries = ConfigKeys.all.flatMap { k =>
      env.get(k.envVar).filterNot(_.isBlank).map(v => k.path -> v.strip())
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
        yield Some(cfg)
    for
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
