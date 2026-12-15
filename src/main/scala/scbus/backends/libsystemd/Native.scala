package scbus

import scala.scalanative.unsafe.{
  CChar,
  CInt,
  CString,
  Ptr,
  Zone,
  extern,
  stackalloc,
  fromCString,
  toCString
}
import scala.scalanative.libc.stdlib.free

@extern
private[scbus] object SdMessage:
  def scbus_new_message(
      bus: Handle,
      dest: CString,
      path: CString,
      iface: CString,
      member: CString
  ): Handle = extern
  def scbus_new_reply(event: Handle): Handle = extern
  def scbus_body_free(body: Handle): Unit = extern
  def scbus_cursor(body: Handle): Handle = extern
  def sd_bus_message_get_signature(m: Handle, complete: CInt): CString = extern
  def sd_bus_message_peek_type(
      m: Handle,
      t: Ptr[CChar],
      contents: Ptr[CString]
  ): CInt = extern
  def sd_bus_message_read_basic(m: Handle, t: CChar, dest: Handle): CInt =
    extern
  def sd_bus_message_append_basic(m: Handle, t: CChar, data: Handle): CInt =
    extern
  def sd_bus_message_open_container(
      m: Handle,
      t: CChar,
      contents: CString
  ): CInt = extern
  def sd_bus_message_close_container(m: Handle): CInt = extern
  def sd_bus_message_enter_container(
      m: Handle,
      t: CChar,
      contents: CString
  ): CInt = extern
  def sd_bus_message_exit_container(m: Handle): CInt = extern
  def sd_bus_message_at_end(m: Handle, complete: CInt): CInt = extern

// Encoding is scoped to an actual outgoing message. Only Variant stores values.
private[scbus] type Encoded = Output => Unit

private[scbus] trait Output:
  def number(t: Char, bits: Long): Unit
  def string(t: Char, value: String): Unit
  def enter(t: Char, contents: String): Unit
  def exit(): Unit
  final def container(t: Char, contents: String)(write: => Unit): Unit =
    enter(t, contents)
    write
    exit()

private[scbus] trait Input:
  def number(t: Char): Long
  def string(t: Char): String
  def peek(): (Char, String)
  def enter(t: Char, contents: String): Unit
  def exit(): Unit
  def end: Boolean
  final def container[A](t: Char, contents: String)(read: => A): A =
    enter(t, contents)
    val value = read
    exit()
    value

private final class MessageOutput(m: Handle) extends Output:
  import SdMessage.*
  private def check(r: Int): Unit =
    if r < 0 then throw DBusException(DBusError.Encoding(NativeValue.errno(-r)))
  def number(t: Char, bits: Long): Unit =
    t match
      case 'y' =>
        val p = stackalloc[Byte]()
        !p = bits.toByte
        check(sd_bus_message_append_basic(m, t.toByte, p.asInstanceOf[Handle]))
      case 'n' | 'q' =>
        val p = stackalloc[Short]()
        !p = bits.toShort
        check(sd_bus_message_append_basic(m, t.toByte, p.asInstanceOf[Handle]))
      case 'b' | 'i' | 'u' | 'h' =>
        val p = stackalloc[Int]()
        !p = bits.toInt
        check(sd_bus_message_append_basic(m, t.toByte, p.asInstanceOf[Handle]))
      case _ =>
        val p = stackalloc[Long]()
        !p = bits
        check(sd_bus_message_append_basic(m, t.toByte, p.asInstanceOf[Handle]))
  def string(t: Char, value: String): Unit = Zone {
    check(sd_bus_message_append_basic(m, t.toByte, NativeValue.cstring(value)))
  }
  def enter(t: Char, contents: String): Unit = Zone {
    check(
      sd_bus_message_open_container(m, t.toByte, NativeValue.cstring(contents))
    )
  }
  def exit(): Unit = check(sd_bus_message_close_container(m))

private[scbus] final class MessageInput(body: Handle) extends Input:
  import SdMessage.*
  private val m = scbus_cursor(body)
  def signature: String = NativeValue.text(sd_bus_message_get_signature(m, 1))
  private def check(r: Int): Unit =
    if r <= 0 then
      throw new DecodingFailure(
        if r < 0 then NativeValue.errno(-r) else "Unexpected end of message"
      )
  def number(t: Char): Long =
    t match
      case 'y' =>
        val p = stackalloc[Byte]()
        check(sd_bus_message_read_basic(m, t.toByte, p.asInstanceOf[Handle]))
        (!p).toLong
      case 'n' | 'q' =>
        val p = stackalloc[Short]()
        check(sd_bus_message_read_basic(m, t.toByte, p.asInstanceOf[Handle]))
        (!p).toLong
      case 'b' | 'i' | 'u' | 'h' =>
        val p = stackalloc[Int]()
        check(sd_bus_message_read_basic(m, t.toByte, p.asInstanceOf[Handle]))
        (!p).toLong
      case _ =>
        val p = stackalloc[Long]()
        check(sd_bus_message_read_basic(m, t.toByte, p.asInstanceOf[Handle]))
        !p
  def string(t: Char): String =
    val p = stackalloc[CString]()
    check(sd_bus_message_read_basic(m, t.toByte, p.asInstanceOf[Handle]))
    NativeValue.text(!p)
  def peek(): (Char, String) =
    val t = stackalloc[CChar]()
    val contents = stackalloc[CString]()
    !contents = null
    check(sd_bus_message_peek_type(m, t, contents))
    ((!t).toChar, NativeValue.text(!contents))
  def enter(t: Char, contents: String): Unit = Zone {
    check(
      sd_bus_message_enter_container(m, t.toByte, NativeValue.cstring(contents))
    )
  }
  def exit(): Unit = check(sd_bus_message_exit_container(m))
  def end: Boolean =
    val r = sd_bus_message_at_end(m, 0)
    if r < 0 then throw new DecodingFailure(NativeValue.errno(-r))
    r > 0

private[scbus] object NativeValue:
  import SdMessage.*
  def text(s: CString): String =
    if s == null then ""
    else fromCString(s, java.nio.charset.StandardCharsets.UTF_8)
  def errno(code: Int): String = text(
    scala.scalanative.libc.string.strerror(code)
  )
  def cstring(s: String)(using Zone): CString =
    require(!s.contains('\u0000'), "D-Bus strings cannot contain NUL")
    toCString(s, java.nio.charset.StandardCharsets.UTF_8)
  def take(s: CString): String =
    try text(s)
    finally free(s)
  def release[A](body: Handle)(use: Handle => A): A =
    try use(body)
    finally scbus_body_free(body)

  private def fill(body: Handle)(encode: => Encoded): Handle =
    if body == null then
      throw DBusException(DBusError.Transport("Cannot allocate sd-bus message"))
    var complete = false
    try
      encode(new MessageOutput(scbus_cursor(body)))
      complete = true
      body
    finally if !complete then scbus_body_free(body)

  def request(
      address: ObjectAddress,
      interface: String,
      method: String,
      withBus: (Handle => Handle) => Handle
  )(encode: => Encoded): Handle =
    withBus { bus =>
      val body = Zone {
        scbus_new_message(
          bus,
          cstring(address.destination.value),
          cstring(address.path.value),
          cstring(interface),
          cstring(method)
        )
      }
      fill(body)(encode)
    }

  def response(event: Handle)(encode: => Encoded): Handle =
    fill(scbus_new_reply(event))(encode)

  def signal(bus: Handle, path: String, interface: String, member: String)(
      encode: => Encoded
  ): Handle =
    val body = Zone {
      scbus_new_message(
        bus,
        null,
        cstring(path),
        cstring(interface),
        cstring(member)
      )
    }
    fill(body)(encode)

  def tuple(size: Int)(field: Int => Encoded): Encoded = out =>
    var i = 0
    while i < size do
      field(i)(out)
      i += 1

  def mapChildren[A](body: Handle)(read: Input => A): Vector[A] =
    val in = new MessageInput(body)
    val values = Vector.newBuilder[A]
    while !in.end do values += read(in)
    values.result()

  // Property dispatch consumes the interface and member in wire order.
  def propertyField(body: Handle, index: Int): String =
    new MessageInput(body).string('s')
  def propertyValue(body: Handle, codec: Codec[Any], lists: MessageFDs): Any =
    val in = new MessageInput(body)
    MessageFDs.usingLists(lists)(
      in.container('v', codec.signature)(codec.read(in))
    )
  def propertyReply(codec: Codec[Any], value: Any, lists: MessageFDs): Encoded =
    out =>
      MessageFDs.usingLists(lists)(
        out.container('v', codec.signature)(codec.write(out, value))
      )
  def properties(
      fields: Vector[Property[DBusInterface]],
      service: DBusInterface,
      lists: MessageFDs
  ): Encoded = out =>
    out.container('a', "{sv}") {
      fields.foreach { field =>
        field.get.foreach { getter =>
          out.container('e', "sv") {
            out.string('s', field.name)
            propertyReply(field.codec, getter(service), lists)(out)
          }
        }
      }
    }
