package scholarchain.er.pipeline

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder
import scala.jdk.CollectionConverters.*

/** Thread-safe named counters. */
final class Stats:
  private val m = ConcurrentHashMap[String, LongAdder]()
  def inc(k: String, n: Long = 1L): Unit = m.computeIfAbsent(k, _ => LongAdder()).add(n)
  def get(k: String): Long = Option(m.get(k)).fold(0L)(_.sum)
  def snapshot: Seq[(String, Long)] = m.asScala.toSeq.map((k, v) => k -> v.sum).sortBy(_._1)
  def withPrefix(p: String): Seq[(String, Long)] = snapshot.filter(_._1.startsWith(p))
