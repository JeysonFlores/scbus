package scbus

import scala.scalanative.unsafe.{
  CDouble,
  CInt,
  CLongLong,
  CShort,
  CSize,
  CString,
  CUnsignedChar,
  CUnsignedInt,
  CUnsignedLongLong,
  CUnsignedShort,
  Ptr,
  Zone,
  blocking,
  extern,
  fromCString,
  stackalloc,
  toCString
}
import scala.scalanative.unsigned.UnsignedRichInt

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
  @blocking def scbus_poll(bus: Handle): Handle = extern
  def scbus_wake(bus: Handle): Unit = extern
  def scbus_event_free(event: Handle): Unit = extern
  def scbus_event_subscription(event: Handle): CUnsignedInt = extern
  def scbus_event_sender(event: Handle): CString = extern
  def scbus_event_path(event: Handle): CString = extern
  def scbus_event_interface(event: Handle): CString = extern
  def scbus_event_member(event: Handle): CString = extern
  def scbus_event_body(event: Handle): Handle = extern
  def scbus_watch(bus: Handle, name: CString): CUnsignedInt = extern
  def g_bus_unwatch_name(id: CUnsignedInt): Unit = extern
  def scbus_event_is_watch(event: Handle): CInt = extern
  def scbus_dup_fd(fd: CInt): CInt = extern
  def scbus_supports_fds(bus: Handle): CInt = extern
  def scbus_event_fds(event: Handle): Handle = extern
  def g_unix_fd_list_new(): Handle = extern
  def g_unix_fd_list_append(list: Handle, fd: CInt, error: Ptr[Handle]): CInt =
    extern
  def g_unix_fd_list_get(list: Handle, index: CInt, error: Ptr[Handle]): CInt =
    extern
  def g_unix_fd_list_get_length(list: Handle): CInt = extern
  def g_object_ref(obj: Handle): Handle = extern
  def g_object_unref(obj: Handle): Unit = extern
  def g_variant_new_handle(index: CInt): Handle = extern
  def g_variant_get_handle(value: Handle): CInt = extern
  def scbus_reply(event: Handle, body: Handle, fds: Handle): Unit = extern
  def scbus_error(event: Handle, name: CString, message: CString): Unit = extern
  @blocking def scbus_call(
      bus: Handle,
      destination: CString,
      path: CString,
      interface: CString,
      member: CString,
      body: Handle,
      timeout: CInt,
      message: Ptr[CString],
      name: Ptr[CString],
      outgoing: Handle,
      incoming: Ptr[Handle]
  ): Handle = extern
  def scbus_remap_handles(
      value: Handle,
      source: Handle,
      target: Handle
  ): Handle = extern
  def scbus_emit(
      bus: Handle,
      path: CString,
      interface: CString,
      member: CString,
      body: Handle,
      fds: Handle,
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
  def g_variant_get_size(value: Handle): CSize = extern
  def g_variant_get_data(value: Handle): Handle = extern
  def scbus_restore(signature: CString, data: Handle, size: CSize): Handle =
    extern
  def g_variant_builder_new(signature: CString): Handle = extern
  def g_variant_builder_add_value(builder: Handle, value: Handle): Unit = extern
  def g_variant_new_dict_entry(key: Handle, value: Handle): Handle = extern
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

  // Signatures are ASCII. Allocate a Scala copy only for an error message.
  def checkType(value: Handle, expected: String): Unit =
    val sig = Native.g_variant_get_type_string(value)
    var i = 0
    while i < expected.length && sig(i) != 0 && sig(i).toChar == expected(i) do
      i += 1
    if i != expected.length || sig(i) != 0 then
      val actual = this.text(sig)
      throw new DecodingFailure(s"Expected $expected, received $actual")

  def cstring(value: String)(using Zone): CString =
    require(!value.contains('\u0000'), "D-Bus strings cannot contain NUL")
    toCString(value, java.nio.charset.StandardCharsets.UTF_8)

  def take(value: CString): String =
    try this.text(value)
    finally if value != null then Native.g_free(value)

  def parse(signature: String, value: String): Handle = Zone {
    val problem = stackalloc[CString]()
    !problem = null
    val parsed =
      Native.scbus_parse(this.cstring(signature), this.cstring(value), problem)
    if parsed == null then
      throw DBusException(DBusError.Encoding(this.take(!problem)))
    // g_variant_parse already returns an owned, non-floating reference.
    parsed
  }

  // The builder retains non-floating children. Drop our reference immediately,
  // and release any partially built container if an element fails to encode.
  def build(signature: String)(fill: Handle => Unit): Handle =
    val builder = Zone { Native.g_variant_builder_new(this.cstring(signature)) }
    try
      fill(builder)
      Native.g_variant_ref_sink(Native.g_variant_builder_end(builder))
    finally Native.g_variant_builder_unref(builder)

  def tuple(size: Int)(encode: Int => Handle): Handle =
    val fields = if size == 0 then null else stackalloc[Handle](size)
    var count = 0
    try
      while count < size do
        fields(count) = encode(count)
        count += 1
      Native.g_variant_ref_sink(
        Native.g_variant_new_tuple(fields, size.toUSize)
      )
    finally
      while count > 0 do
        count -= 1
        Native.g_variant_unref(fields(count))

  def child[A](value: Handle, index: Int)(read: Handle => A): A =
    this.release(Native.g_variant_get_child_value(value, index.toUSize))(read)

  def mapChildren[A](value: Handle)(read: Handle => A): Vector[A] =
    Vector.tabulate(Native.g_variant_n_children(value).toInt)(index =>
      this.child(value, index)(read)
    )
