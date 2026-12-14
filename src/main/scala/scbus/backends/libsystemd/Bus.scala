package scbus.backends.libsystemd

import scbus.{DBusError, DBusException, Handle, NativeValue}
import scala.scalanative.unsafe.{CInt, CString, Ptr, Zone, extern, stackalloc}

@extern
private object SdBus:
  def sd_bus_open_system(bus: Ptr[Handle]): CInt = extern
  def sd_bus_open_user(bus: Ptr[Handle]): CInt = extern
  def scbus_attach(bus: Handle, message: Ptr[CString]): Handle = extern

private[scbus] object Bus:
  def open(system: Boolean): Handle = Zone {
    val connection = stackalloc[Handle]()
    val problem = stackalloc[CString]()
    !problem = null
    val status =
      if system then SdBus.sd_bus_open_system(connection)
      else SdBus.sd_bus_open_user(connection)
    if status < 0 then
      val detail = scala.scalanative.libc.string.strerror(-status)
      throw DBusException(DBusError.Transport(NativeValue.text(detail)))

    // The worker takes ownership even when initialization fails.
    val result = SdBus.scbus_attach(!connection, problem)
    if result == null then
      throw DBusException(DBusError.Transport(NativeValue.take(!problem)))
    result
  }
