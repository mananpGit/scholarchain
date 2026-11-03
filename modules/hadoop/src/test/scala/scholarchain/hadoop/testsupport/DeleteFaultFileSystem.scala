package scholarchain.hadoop.testsupport

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{LocalFileSystem, Path}

/** A local file system whose `delete` misbehaves for one directory name, to test what a job does
  * when it cannot remove its working files. A public class with no arguments, as Hadoop builds it by
  * name from `fs.file.impl`.
  */
class DeleteFaultFileSystem extends LocalFileSystem:
  import DeleteFaultFileSystem.*

  override def delete(path: Path, recursive: Boolean): Boolean =
    val conf = getConf
    if conf != null && path.getName == conf.get(Target) then
      conf.get(Mode) match
        case Refuse => false
        case LieDeleted => true
        case GoneAlready =>
          super.delete(path, recursive)
          false
    else super.delete(path, recursive)

object DeleteFaultFileSystem:
  private val Target = "scholarchain.test.delete-fault.target"
  private val Mode = "scholarchain.test.delete-fault.mode"

  /** Returns false and leaves the directory. */
  val Refuse = "refuse"

  /** Returns true and leaves the directory. */
  val LieDeleted = "lie-deleted"

  /** Removes the directory and returns false, as for a path that was already gone. */
  val GoneAlready = "gone-already"

  def on(conf: Configuration, directory: String, mode: String): Configuration =
    conf.set("fs.file.impl", classOf[DeleteFaultFileSystem].getName)
    conf.setBoolean("fs.file.impl.disable.cache", true)
    conf.set(Target, directory)
    conf.set(Mode, mode)
    conf
