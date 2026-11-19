package scholarchain.storage.dynamodb

import scholarchain.storage.StorageError
import scholarchain.storage.retry.{JitterSource, RetryClassifier, RetryPolicy, Sleeper}

import scala.annotation.tailrec
import scala.util.control.NonFatal

/** The retry loop of one BatchWriteItem chunk, shared by the DynamoDB adapter and the in-memory
  * fake. One budget covers both kinds of partial failure: a call that throws a retryable error
  * and a call that returns unprocessed items each use one attempt. So a chunk makes at most
  * `policy.maxAttempts` calls in total (6 with the default policy), never attempts times attempts.
  *
  * `send` writes the pending requests and returns the ones the service left unprocessed.
  */
object BatchRetry:
  final case class Result(calls: Int, retriedRequests: Int)

  def run[A](operation: String, pending: Seq[A], policy: RetryPolicy)(send: Seq[A] => Seq[A])(using
      sleeper: Sleeper,
      jitter: JitterSource
  ): Either[StorageError, Result] =
    @tailrec
    def loop(todo: Seq[A], attempt: Int, retried: Int): Either[StorageError, Result] =
      val outcome =
        try Right(send(todo))
        catch case NonFatal(e) => Left(e)
      outcome match
        case Right(left) if left.isEmpty => Right(Result(attempt, retried))
        case Left(e) if !RetryClassifier.isRetryable(e) =>
          Left(
            StorageError.ServiceFailure(operation, s"${e.getClass.getSimpleName}: ${e.getMessage}")
          )
        case other if attempt >= policy.maxAttempts =>
          val why = other.fold(
            e => s"last error ${e.getClass.getSimpleName}",
            l => s"${l.size} unprocessed items"
          )
          Left(StorageError.RetriesExhausted(operation, attempt, why))
        case other =>
          sleeper.sleep(policy.delayFor(attempt, jitter.next()))
          other match
            case Right(left) => loop(left, attempt + 1, retried + left.size)
            case Left(_) => loop(todo, attempt + 1, retried)
    loop(pending, 1, 0)
