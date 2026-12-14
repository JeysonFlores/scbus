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
    def encode(value: UnixFD): Handle = value.synchronized {
      val context = MessageFDs.current
      if context == null then
        throw DBusException(
          DBusError.Encoding("UnixFD requires a message descriptor list")
        )
      val index = context.append(value)
      Native.g_variant_ref_sink(Native.g_variant_new_handle(index))
    }
    def decode(value: Handle): UnixFD =
      val context = MessageFDs.current
      if context == null then throw new DecodingFailure("Missing UnixFD list")
      context.read(Native.g_variant_get_handle(value))

/** Each call owns both ancillary lists. Only install the context during
  * synchronous codec traversal, never across a ZIO suspension or user handler.
  */
private[scbus] object MessageFDs:
  private val local = new ThreadLocal[MessageFDs]
  def possible(signature: String): Boolean =
    signature.contains('h') || signature.contains('v')

  def scoped[A](incoming: Handle = null)(op: MessageFDs => A): A =
    val lists = new MessageFDs(incoming)
    try op(lists)
    finally lists.close()

  def current: MessageFDs = this.local.get()
  def usingLists[A](lists: MessageFDs)(op: => A): A =
    if lists == null then op
    else
      val previous = this.current
      this.local.set(lists)
      try op
      finally this.local.set(previous)

private[scbus] final class MessageFDs(
    var incoming: Handle,
    server: Boolean = false
) extends AutoCloseable:
  var outgoing: Handle = null
  private val owned = ArrayBuffer.empty[AutoCloseable]

  def own(value: AutoCloseable): Unit = this.owned += value

  def outputList: Handle =
    if this.outgoing == null then this.outgoing = Native.g_unix_fd_list_new()
    this.outgoing

  def takeOutput(): Handle =
    val result = this.outgoing
    this.outgoing = null
    result

  def encodeVariant(value: Variant, body: Handle, descriptors: Handle): Handle =
    if this.server then this.own(value)
    val copy = Native.scbus_remap_handles(body, descriptors, this.outputList)
    if copy == null then
      throw DBusException(DBusError.Encoding("Cannot copy variant descriptors"))
    copy

  def append(fd: UnixFD): Int =
    if this.server then this.owned += fd
    val index = Native.g_unix_fd_list_append(this.outputList, fd.value, null)
    if index < 0 then
      throw DBusException(DBusError.Encoding("Cannot duplicate UnixFD"))
    index

  def read(index: Int): UnixFD =
    if this.incoming == null || index < 0 || index >= Native
        .g_unix_fd_list_get_length(this.incoming)
    then throw new DecodingFailure(s"Invalid UnixFD index $index")
    val fd = Native.g_unix_fd_list_get(this.incoming, index, null)
    if fd < 0 then throw new DecodingFailure("Cannot duplicate received UnixFD")
    val value = UnixFD.adopt(fd)
    this.owned += value
    value

  // Transfer ownership only after every output has decoded successfully.
  def transfer(): Unit = this.owned.clear()

  def releaseIncoming(): Unit =
    if this.incoming != null then Native.g_object_unref(this.incoming)
    this.incoming = null

  override def close(): Unit =
    this.owned.foreach(_.close())
    this.owned.clear()
    this.releaseIncoming()
    if this.outgoing != null then Native.g_object_unref(this.outgoing)
    this.outgoing = null
