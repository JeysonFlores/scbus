package scbus.middleware

import scbus.{DBusError, DBusException, Handle, NativeValue}
import scala.scalanative.unsafe.{CInt, CString, Ptr, Zone, extern, stackalloc}

@extern
private object GDBus:
  def scbus_open(system: CInt, message: Ptr[CString]): Handle = extern

private[scbus] object Backend:
  def open(system: Boolean): Handle = Zone {
    val problem = stackalloc[CString]()
    !problem = null
    val result = GDBus.scbus_open(if system then 1 else 0, problem)
    if result == null then
      throw DBusException(DBusError.Transport(NativeValue.take(!problem)))
    result
  }
