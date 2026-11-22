package scholarchain.services.http

import scholarchain.services.api.ApiError

import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8

/** One HTTP request, independent of the server implementation, so routes are tested without a
  * socket. Header names are lower case. `body` has already been bounded by the transport.
  */
final case class ApiRequest(
    method: String,
    path: String,
    query: Map[String, Seq[String]],
    headers: Map[String, Seq[String]],
    body: Array[Byte]
):
  def header(name: String): Option[String] =
    headers.get(name.toLowerCase(java.util.Locale.ROOT)).flatMap(_.headOption)

  def param(name: String): Option[String] = query.get(name).flatMap(_.headOption)

object ApiRequest:
  /** A request built from a raw query string (`a=1&b=2`, percent-encoded). */
  def of(
      method: String,
      path: String,
      rawQuery: Option[String] = None,
      headers: Seq[(String, String)] = Nil,
      body: Array[Byte] = Array.emptyByteArray
  ): ApiRequest =
    ApiRequest(
      method.toUpperCase(java.util.Locale.ROOT),
      path,
      parseQuery(rawQuery.getOrElse("")),
      headers
        .groupMap(_._1.toLowerCase(java.util.Locale.ROOT))(_._2)
        .view
        .mapValues(_.toSeq)
        .toMap,
      body
    )

  /** Parses `a=1&b=x%20y`. A pair that cannot be decoded is dropped. */
  def parseQuery(raw: String): Map[String, Seq[String]] =
    if raw == null || raw.isEmpty then Map.empty
    else
      raw
        .split('&')
        .toSeq
        .filter(_.nonEmpty)
        .flatMap { kv =>
          val i = kv.indexOf('=')
          val (k, v) = if i < 0 then (kv, "") else (kv.take(i), kv.drop(i + 1))
          try Some(URLDecoder.decode(k, UTF_8) -> URLDecoder.decode(v, UTF_8))
          catch case _: IllegalArgumentException => None
        }
        .groupMap(_._1)(_._2)

/** One HTTP response. `json` bodies are written with ujson; `text` bodies (metrics) as UTF-8. */
final case class ApiResponse(
    status: Int,
    json: Option[ujson.Value],
    headers: Vector[(String, String)] = Vector.empty,
    text: Option[String] = None
):
  def withHeader(name: String, value: String): ApiResponse =
    copy(headers = headers.filterNot(_._1.equalsIgnoreCase(name)) :+ (name -> value))

  def header(name: String): Option[String] = headers.find(_._1.equalsIgnoreCase(name)).map(_._2)

  def contentType: String =
    if json.isDefined then "application/json; charset=utf-8"
    else "text/plain; version=0.0.4; charset=utf-8"

  def bodyBytes: Array[Byte] =
    json
      .map(j => ujson.write(j).getBytes(UTF_8))
      .orElse(text.map(_.getBytes(UTF_8)))
      .getOrElse(Array.emptyByteArray)

  /** The JSON body as an object (tests). */
  def obj: ujson.Obj = json.collect { case o: ujson.Obj => o }.getOrElse(ujson.Obj())

object ApiResponse:
  def json(status: Int, body: ujson.Value): ApiResponse = ApiResponse(status, Some(body))

  def error(e: ApiError, requestId: String, traceId: String): ApiResponse =
    val r = ApiResponse(e.status, Some(e.toJson(requestId, traceId)))
    e.retryAfterSeconds.fold(r)(s => r.withHeader("Retry-After", s.toString))

  def text(status: Int, body: String): ApiResponse = ApiResponse(status, None, text = Some(body))
