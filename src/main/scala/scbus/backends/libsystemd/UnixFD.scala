package scbus

import scala.collection.mutable.ArrayBuffer
import scala.scalanative.posix.unistd

/** An owned Unix descriptor. Clients retain their inputs and own their results.
  * Method parameters and returned descriptors are closed after dispatch.
  * Property getters and signal emitters keep ownership. Successful setters own
  * their inputs. Signal and property observers borrow values for the callback.
  * Use duplicate() to keep an independent copy.
  */
final class UnixFD private (private var descriptor: Int) extends AutoCloseable:
  def value: Int = this.synchronized {
    if this.descriptor < 0 then throw new IllegalStateException("Closed UnixFD")
    this.descriptor
  }

  def duplicate(): UnixFD = this.synchronized {
    val copy = Transport.scbus_dup_fd(this.value)
    if copy < 0 then throw new java.io.IOException("Cannot duplicate UnixFD")
    UnixFD.adopt(copy)
  }

  override def close(): Unit = this.synchronized {
    if this.descriptor >= 0 then
      val fd = this.descriptor
      this.descriptor = -1
      unistd.close(fd)
      ()
  }

object UnixFD:
  /** Take ownership of an open descriptor without duplicating it. */
  def adopt(fd: Int): UnixFD =
    require(fd >= 0, "Invalid Unix file descriptor")
    new UnixFD(fd)

  given Codec[UnixFD] with
    val signature = "h"
    override def closeResult(value: UnixFD): Unit =
      if value != null then value.close()
    def write(out: Output, value: UnixFD): Unit = value.synchronized {
      MessageFDs.trackResult(value)
      out.number('h', value.value.toLong)
    }
    def decode(in: Input): UnixFD = MessageFDs.read(in.number('h').toInt)

private[scbus] object MessageFDs:
  private val local = new ThreadLocal[MessageFDs]
  def possible(signature: String): Boolean =
    signature.contains('h') || signature.contains('v')
  def scoped[A]()(op: MessageFDs => A): A =
    val scope = new MessageFDs(null)
    try op(scope)
    finally scope.close()

  def usingLists[A](lists: MessageFDs)(op: => A): A =
    if lists == null then op
    else
      val previous = local.get()
      local.set(lists)
      try op
      finally local.set(previous)

  def trackResult(value: AutoCloseable): Unit =
    val scope = local.get()
    if scope != null && scope.server then scope.own(value)

  def received(value: AutoCloseable): Unit =
    val scope = local.get()
    if scope != null then scope.own(value)

  def read(fd: Int): UnixFD =
    val copy = Transport.scbus_dup_fd(fd)
    if copy < 0 then
      throw new DecodingFailure("Cannot duplicate received UnixFD")
    val result = UnixFD.adopt(copy)
    received(result)
    result

// The native message owns its ancillary data. Only independently duplicated
// descriptors and snapshots need Scala-side cleanup.
private[scbus] final class MessageFDs(
    var incoming: Handle,
    val server: Boolean = false
) extends AutoCloseable:
  private val owned = ArrayBuffer.empty[AutoCloseable]
  def own(value: AutoCloseable): Unit = owned += value
  def outgoing: Handle = null
  def releaseIncoming(): Unit = incoming = null
  def transfer(): Unit = owned.clear()
  def close(): Unit =
    owned.foreach(_.close())
    owned.clear()
