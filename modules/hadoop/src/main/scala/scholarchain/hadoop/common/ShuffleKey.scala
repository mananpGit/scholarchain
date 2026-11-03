package scholarchain.hadoop.common

import org.apache.hadoop.io.{Text, WritableComparator, WritableUtils}
import org.apache.hadoop.mapreduce.Partitioner

import java.nio.charset.StandardCharsets.UTF_8

/** The composite shuffle key used by every job: `<kind>|<rest of group>` NUL `<sort>`.
  *
  * The group part decides the partition and the reducer group. The sort part orders the values
  * inside a group, so a reducer sees them in a fixed order however map tasks finish, and can stream
  * them without buffering. NUL is the smallest byte, so raw byte order on the whole key keeps every
  * group contiguous, provided no group holds NUL.
  *
  * Source data can hold any character, including NUL, so a group built from source text must be
  * checked with [[ShuffleKey.clean]] first, and its record rejected if the check fails. `apply`
  * refusing a NUL is then only a guard against a bug in this module. Groups built from a validated
  * core record's IDs and keys need no check, because core's source-key rule refuses control
  * characters. Some of those groups use U+0001 as their own separator.
  */
object ShuffleKey:
  val Separator: Char = '\u0000'

  def apply(group: String, sort: String): String =
    require(group.indexOf(Separator) < 0, "a shuffle group cannot contain NUL")
    group + Separator + sort

  /** False for a group that holds a control character and so cannot be shuffled safely. */
  def clean(group: String): Boolean = !group.exists(Character.isISOControl)

  def group(key: String): String =
    val i = key.indexOf(Separator)
    if i < 0 then key else key.substring(0, i)

  def sort(key: String): String =
    val i = key.indexOf(Separator)
    if i < 0 then "" else key.substring(i + 1)

  /** The kind that selects a reducer branch: the text before the first `|` of the group. */
  def kind(key: String): String =
    val g = group(key)
    val i = g.indexOf('|')
    if i < 0 then g else g.substring(0, i)

/** FNV-1a over 64 bits. Defined only by its bytes, so it gives the same value on every JVM. */
object StableKeyHash:
  private val OffsetBasis = 0xcbf29ce484222325L
  private val Prime = 0x100000001b3L

  def fnv1a64(bytes: Array[Byte], from: Int, until: Int): Long =
    var h = OffsetBasis
    var i = from
    while i < until do
      h = (h ^ (bytes(i) & 0xffL)) * Prime
      i += 1
    h

  def fnv1a64(s: String): Long =
    val b = s.getBytes(UTF_8)
    fnv1a64(b, 0, b.length)

  /** Non-negative partition of a hash; `floorMod` so that a negative hash needs no special case. */
  def partition(hash: Long, partitions: Int): Int =
    Math.floorMod(hash, partitions.toLong).toInt

/** Explicit partition strategy of every job: FNV-1a of the UTF-8 group bytes, modulo the reducers. */
final class StableGroupPartitioner extends Partitioner[Text, Text]:
  override def getPartition(key: Text, value: Text, numPartitions: Int): Int =
    val bytes = key.getBytes
    val end = GroupBytes.groupEnd(bytes, 0, key.getLength)
    StableKeyHash.partition(StableKeyHash.fnv1a64(bytes, 0, end), numPartitions)

private object GroupBytes:
  def groupEnd(bytes: Array[Byte], start: Int, length: Int): Int =
    val limit = start + length
    var i = start
    while i < limit && bytes(i) != 0 do i += 1
    i

/** Groups reducer input by the group part of the key only. Sorting stays raw byte order. */
final class GroupOnlyComparator extends WritableComparator(classOf[Text], true):
  override def compare(b1: Array[Byte], s1: Int, l1: Int, b2: Array[Byte], s2: Int, l2: Int): Int =
    val prefix1 = WritableUtils.decodeVIntSize(b1(s1))
    val prefix2 = WritableUtils.decodeVIntSize(b2(s2))
    val start1 = s1 + prefix1
    val start2 = s2 + prefix2
    val end1 = GroupBytes.groupEnd(b1, start1, l1 - prefix1)
    val end2 = GroupBytes.groupEnd(b2, start2, l2 - prefix2)
    WritableComparator.compareBytes(b1, start1, end1 - start1, b2, start2, end2 - start2)

  override def compare(
      a: org.apache.hadoop.io.WritableComparable[?],
      b: org.apache.hadoop.io.WritableComparable[?]
  ): Int =
    val x = a.asInstanceOf[Text]
    val y = b.asInstanceOf[Text]
    val endX = GroupBytes.groupEnd(x.getBytes, 0, x.getLength)
    val endY = GroupBytes.groupEnd(y.getBytes, 0, y.getLength)
    WritableComparator.compareBytes(x.getBytes, 0, endX, y.getBytes, 0, endY)
