package scholarchain.storage

import java.security.MessageDigest

/** SHA-256 content hashes in the core reference form `sha256:<64 lowercase hex>` (the same form
  * as `StableHash.textSha256`, which hashes the UTF-8 bytes of a string).
  */
object Sha256:
  def ofBytes(bytes: Array[Byte]): String =
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
    "sha256:" + hash.map(b => f"${b & 0xff}%02x").mkString

  def ofText(text: String): String = ofBytes(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))

  /** Streams the file through the digest (constant memory, for multi-gigabyte Parquet files). */
  def ofFile(path: java.nio.file.Path): String =
    val md = MessageDigest.getInstance("SHA-256")
    val buf = new Array[Byte](1 << 20)
    scala.util.Using.resource(java.nio.file.Files.newInputStream(path)) { in =>
      var n = in.read(buf)
      while n >= 0 do
        if n > 0 then md.update(buf, 0, n)
        n = in.read(buf)
    }
    "sha256:" + md.digest().map(b => f"${b & 0xff}%02x").mkString
