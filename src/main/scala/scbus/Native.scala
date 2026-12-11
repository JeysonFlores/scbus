package scbus

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

private[scbus] type Handle = Ptr[Byte]

@extern
private[scbus] object Native:
  def scbus_open(system: CInt, message: Ptr[CString]): Handle = extern
  def scbus_ref(bus: Handle): Unit = extern
  def scbus_unref(bus: Handle): Unit = extern
  def scbus_closed(bus: Handle): CInt = extern
  def scbus_close(bus: Handle): Unit = extern
  def scbus_register(
      bus: Handle,
      path: CString,
      xml: CString,
      message: Ptr[CString]
  ): CUnsignedInt = extern
  def scbus_unregister(bus: Handle, id: CUnsignedInt): Unit = extern
  def scbus_subscribe(
      bus: Handle,
      sender: CString,
      path: CString,
      interface: CString,
      member: CString
  ): CUnsignedInt = extern
  def scbus_unsubscribe(bus: Handle, id: CUnsignedInt): Unit = extern
  def scbus_poll(bus: Handle): Handle = extern
  def scbus_wake(bus: Handle): Unit = extern
  def scbus_event_free(event: Handle): Unit = extern
  def scbus_event_subscription(event: Handle): CUnsignedInt = extern
  def scbus_event_sender(event: Handle): CString = extern
  def scbus_event_path(event: Handle): CString = extern
  def scbus_event_interface(event: Handle): CString = extern
  def scbus_event_member(event: Handle): CString = extern
  def scbus_event_body(event: Handle): Handle = extern
  def scbus_reply(event: Handle, body: Handle): Unit = extern
  def scbus_error(event: Handle, name: CString, message: CString): Unit = extern
  def scbus_call(
      bus: Handle,
      destination: CString,
      path: CString,
      interface: CString,
      member: CString,
      body: Handle,
      timeout: CInt,
      message: Ptr[CString],
      name: Ptr[CString]
  ): Handle = extern
  def scbus_emit(
      bus: Handle,
      path: CString,
      interface: CString,
      member: CString,
      body: Handle,
      message: Ptr[CString]
  ): CInt = extern
  def scbus_parse(
      signature: CString,
      value: CString,
      message: Ptr[CString]
  ): Handle = extern
  def scbus_dict_new(): Handle = extern
  def scbus_dict_add(builder: Handle, key: CString, value: Handle): Unit =
    extern
  def g_variant_builder_end(builder: Handle): Handle = extern
  def g_variant_builder_unref(builder: Handle): Unit = extern
  def g_free(value: Handle): Unit = extern
  def g_variant_ref_sink(value: Handle): Handle = extern
  def g_variant_unref(value: Handle): Unit = extern
  def g_variant_get_type_string(value: Handle): CString = extern
  def g_variant_get_string(value: Handle, length: Ptr[CSize]): CString = extern
  def g_variant_print(value: Handle, typeAnnotate: CInt): CString = extern
  def g_variant_n_children(value: Handle): CSize = extern
  def g_variant_get_child_value(value: Handle, index: CSize): Handle = extern
  def g_variant_new_boolean(value: CInt): Handle = extern
  def g_variant_get_boolean(value: Handle): CInt = extern
  def g_variant_new_int16(value: CShort): Handle = extern
  def g_variant_get_int16(value: Handle): CShort = extern
  def g_variant_new_int32(value: CInt): Handle = extern
  def g_variant_get_int32(value: Handle): CInt = extern
  def g_variant_new_int64(value: CLongLong): Handle = extern
  def g_variant_get_int64(value: Handle): CLongLong = extern
  def g_variant_new_double(value: CDouble): Handle = extern
  def g_variant_get_double(value: Handle): CDouble = extern
  def g_variant_new_byte(value: CUnsignedChar): Handle = extern
  def g_variant_get_byte(value: Handle): CUnsignedChar = extern
  def g_variant_new_uint16(value: CUnsignedShort): Handle = extern
  def g_variant_get_uint16(value: Handle): CUnsignedShort = extern
  def g_variant_new_uint32(value: CUnsignedInt): Handle = extern
  def g_variant_get_uint32(value: Handle): CUnsignedInt = extern
  def g_variant_new_uint64(value: CUnsignedLongLong): Handle = extern
  def g_variant_get_uint64(value: Handle): CUnsignedLongLong = extern
  def g_variant_new_string(value: CString): Handle = extern
  def g_variant_new_variant(value: Handle): Handle = extern
  def g_variant_new_tuple(values: Ptr[Handle], length: CSize): Handle = extern

private[scbus] object NativeValue:
  def release[A](value: Handle)(use: Handle => A): A =
    try use(value)
    finally Native.g_variant_unref(value)

  def text(value: CString): String =
    if value == null then ""
    else fromCString(value, java.nio.charset.StandardCharsets.UTF_8)

  def cstring(value: String)(using Zone): CString =
    require(!value.contains('\u0000'), "D-Bus strings cannot contain NUL")
    toCString(value, java.nio.charset.StandardCharsets.UTF_8)

  def take(value: CString): String =
    try text(value)
    finally if value != null then Native.g_free(value)

  def parse(signature: String, value: String): Handle = Zone {
    val problem = stackalloc[CString]()
    !problem = null
    val parsed = Native.scbus_parse(cstring(signature), cstring(value), problem)
    if parsed == null then
      throw DBusException(DBusError.Encoding(take(!problem)))
    Native.g_variant_ref_sink(parsed)
  }

  def tuple(values: Vector[Handle]): Handle =
    val children =
      if values.isEmpty then null else stackalloc[Handle](values.size)
    values.zipWithIndex.foreach { (value, index) => children(index) = value }
    Native.g_variant_ref_sink(
      Native.g_variant_new_tuple(children, values.size.toUSize)
    )

  /** Keeps the child references alive for `use` and releases them before
    * returning.
    */
  def children[A](value: Handle)(use: Vector[Handle] => A): A =
    val values = Vector.tabulate(Native.g_variant_n_children(value).toInt) {
      index =>
        Native.g_variant_get_child_value(value, index.toUSize)
    }
    try use(values)
    finally values.foreach(Native.g_variant_unref)
