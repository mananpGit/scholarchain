package scholarchain.er.io

import java.nio.file.{Files, Path}
import java.security.MessageDigest

/** SHA-256 digests as lowercase hex. Callers learn only the digest, never the content. */
object Digest:
  def sha256File(p: Path): String =
    val md = MessageDigest.getInstance("SHA-256")
    val in = Files.newInputStream(p)
    try
      val buf = new Array[Byte](1 << 20)
      var n = in.read(buf)
      while n >= 0 do
        md.update(buf, 0, n)
        n = in.read(buf)
    finally in.close()
    hex(md.digest())

  def sha256Bytes(b: Array[Byte]): String =
    hex(MessageDigest.getInstance("SHA-256").digest(b))

  private def hex(d: Array[Byte]): String = d.map(b => f"${b & 0xff}%02x").mkString
