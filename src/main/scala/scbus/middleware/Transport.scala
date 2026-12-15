package scbus

import scala.scalanative.unsafe.{
  CInt,
  CString,
  CUnsignedInt,
  Ptr,
  blocking,
  extern
}

private[scbus] type Handle = Ptr[Byte]

/** Shared ABI implemented by the selected native transport. */
@extern
private[scbus] object Transport:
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
  def scbus_unwatch(bus: Handle, id: CUnsignedInt): Unit = extern
  def scbus_event_is_watch(event: Handle): CInt = extern
  def scbus_dup_fd(fd: CInt): CInt = extern
  def scbus_supports_fds(bus: Handle): CInt = extern
  def scbus_event_fds(event: Handle): Handle = extern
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
  def scbus_emit(
      bus: Handle,
      path: CString,
      interface: CString,
      member: CString,
      body: Handle,
      fds: Handle,
      message: Ptr[CString]
  ): CInt = extern
