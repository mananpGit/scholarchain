package scholarchain.services.app

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters.*

/** Process metrics in the Prometheus text exposition format (`GET /metrics`, authenticated).
  * Label values are route templates, status codes, states and breaker names only: never a path
  * with IDs, a query string, a header, or request text.
  */
final class Metrics:
  private val counters = ConcurrentHashMap[(String, Seq[(String, String)]), AtomicLong]()
  private val gauges = ConcurrentHashMap[(String, Seq[(String, String)]), () => Double]()

  def inc(name: String, labels: (String, String)*): Unit = add(name, 1, labels*)

  def add(name: String, n: Long, labels: (String, String)*): Unit =
    counters.computeIfAbsent((name, labels.sorted), _ => AtomicLong(0)).addAndGet(n): Unit

  def gauge(name: String, labels: (String, String)*)(f: => Double): Unit =
    gauges.put((name, labels.sorted), () => f): Unit

  def counter(name: String, labels: (String, String)*): Long =
    Option(counters.get((name, labels.sorted))).fold(0L)(_.get)

  private def esc(v: String): String =
    v.flatMap {
      case '\\' => "\\\\"
      case '"' => "\\\""
      case '\n' => "\\n"
      case c => c.toString
    }

  private def line(name: String, labels: Seq[(String, String)], v: String): String =
    val l =
      if labels.isEmpty then ""
      else labels.map((k, x) => s"""$k="${esc(x)}"""").mkString("{", ",", "}")
    s"$name$l $v"

  def render: String =
    val cs = counters.asScala.toSeq.sortBy(k => (k._1._1, k._1._2.toString))
    val gs = gauges.asScala.toSeq.sortBy(k => (k._1._1, k._1._2.toString))
    val counterLines = cs.groupBy(_._1._1).toSeq.sortBy(_._1).flatMap { (name, xs) =>
      s"# TYPE $name counter" +: xs.map((k, v) => line(name, k._2, v.get.toString))
    }
    val gaugeLines = gs.groupBy(_._1._1).toSeq.sortBy(_._1).flatMap { (name, xs) =>
      s"# TYPE $name gauge" +: xs.map((k, f) =>
        val v = scala.util.Try(f()).getOrElse(Double.NaN)
        line(name, k._2, if v.isWhole then v.toLong.toString else v.toString)
      )
    }
    (counterLines ++ gaugeLines).mkString("", "\n", "\n")
