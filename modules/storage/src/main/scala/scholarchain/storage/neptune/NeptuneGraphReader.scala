package scholarchain.storage.neptune

import scholarchain.core.config.NeptuneConfig
import scholarchain.storage.StorageError
import scholarchain.storage.aws.DocumentJson
import scholarchain.storage.ports.{GraphReader, ReadQuery}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.neptunedata.model.ExecuteOpenCypherQueryRequest

/** Runtime [[GraphReader]] on the Neptune openCypher HTTPS endpoint. It accepts only a
  * [[ReadQuery]] (parameterised, read clauses only), sends the parameters as a JSON map, and never
  * calls a loader, write, or management API. The runtime IAM role grants only read actions
  * (`neptune-db:ReadDataViaQuery`, see STORAGE-DESIGN.md).
  */
final class NeptuneGraphReader private (
    client: NeptunedataClient,
    private[storage] val retry: RetryPolicy
)(using
    Sleeper,
    JitterSource
) extends GraphReader:
  def read(query: ReadQuery): Either[StorageError, Seq[ujson.Obj]] =
    val request = ExecuteOpenCypherQueryRequest
      .builder()
      .openCypherQuery(query.text)
      .parameters(query.parametersJson)
      .build()
    retry.run("neptune:ExecuteOpenCypherQuery")(client.executeOpenCypherQuery(request)).flatMap {
      r =>
        DocumentJson.toJson(r.results()) match
          case ujson.Arr(rows) =>
            Right(rows.toSeq.collect { case o: ujson.Obj => o })
          case ujson.Null => Right(Nil)
          case other =>
            Left(
              StorageError.ServiceFailure(
                "neptune:ExecuteOpenCypherQuery",
                s"unexpected results shape: ${other.toString.take(200)}"
              )
            )
    }

object NeptuneGraphReader:
  /** The runtime reader. Refuses a configuration that is not read-only, so the runtime can never
    * be wired with the bulk loader's settings.
    */
  def runtime(client: NeptunedataClient, config: NeptuneConfig, retry: RetryPolicy)(using
      Sleeper,
      JitterSource
  ): Either[StorageError, GraphReader] =
    if !config.readOnly then
      Left(
        StorageError.Unsupported(
          "the runtime graph reader requires storage.neptune.read-only = true"
        )
      )
    else Right(NeptuneGraphReader(client, retry))
