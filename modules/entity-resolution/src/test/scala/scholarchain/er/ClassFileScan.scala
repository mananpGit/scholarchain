package scholarchain.er

import java.io.{ByteArrayInputStream, DataInputStream}

/** The constant pool of one compiled class: what the class names, calls, and holds as literals.
  * A minimal reader of the JVM class-file format (JVMS 4.4), enough for structural checks; it never
  * loads or runs the class.
  */
final case class ClassFileScan(
    name: String,
    utf8: Vector[String],
    strings: Vector[String],
    classes: Vector[String],
    members: Vector[(String, String, String)]
):
  /** Every class name, descriptor, signature, and literal text in the pool. */
  def mentions(s: String): Boolean = utf8.exists(_.contains(s))

  def calls(owner: String, method: String): Boolean =
    members.exists((o, n, _) => o == owner && n == method)

  def refersToClass(owner: String): Boolean =
    classes.contains(owner) || members.exists(_._1 == owner)

object ClassFileScan:
  def parse(bytes: Array[Byte]): ClassFileScan =
    val in = DataInputStream(ByteArrayInputStream(bytes))
    require(in.readInt() == 0xcafebabe, "not a class file")
    in.readUnsignedShort() // minor
    in.readUnsignedShort() // major
    val count = in.readUnsignedShort()
    val tag = new Array[Int](count)
    val text = new Array[String](count)
    val a = new Array[Int](count)
    val b = new Array[Int](count)
    var i = 1
    while i < count do
      val t = in.readUnsignedByte()
      tag(i) = t
      t match
        case 1 => text(i) = in.readUTF()
        case 3 | 4 => in.readInt()
        case 5 | 6 =>
          in.readLong()
          i += 1 // takes two slots
        case 7 | 8 | 16 | 19 | 20 => a(i) = in.readUnsignedShort()
        case 9 | 10 | 11 | 12 | 17 | 18 =>
          a(i) = in.readUnsignedShort()
          b(i) = in.readUnsignedShort()
        case 15 =>
          in.readUnsignedByte()
          a(i) = in.readUnsignedShort()
        case other => throw IllegalArgumentException(s"unknown constant tag $other at $i")
      i += 1
    in.readUnsignedShort() // access flags
    val thisClass = in.readUnsignedShort()
    def utf(j: Int): String = if j > 0 && j < count && tag(j) == 1 then text(j) else ""
    def cls(j: Int): String = if j > 0 && j < count && tag(j) == 7 then utf(a(j)) else ""
    val idx = (1 until count).toVector
    ClassFileScan(
      name = cls(thisClass),
      utf8 = idx.filter(tag(_) == 1).map(text(_)),
      strings = idx.filter(tag(_) == 8).map(j => utf(a(j))),
      classes = idx.filter(tag(_) == 7).map(j => utf(a(j))),
      members = idx
        .filter(j => tag(j) == 9 || tag(j) == 10 || tag(j) == 11)
        .map { j =>
          val nt = b(j)
          (cls(a(j)), utf(a(nt)), utf(b(nt)))
        }
    )
