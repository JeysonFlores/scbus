package com.github.jeysonflores.scbus
package domain

class DBusSignal[T](
    val name: Option[String] = None,
    val signature: Option[String] = None
):
  val my_type: T = null.asInstanceOf[T]
  val connectionPtr: Option[String] = None
  val signalId: Option[Int] = None

  def emit(value: T): Unit =
    if (connectionPtr.isEmpty || signalId.isEmpty) then return
    println(s"Send $value to g_signal_emit C function")
end DBusSignal
