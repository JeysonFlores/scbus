package com.github.jeysonflores.scbus
package domain

class DBusProperty[T](
    val name: Option[String] = None,
    val signature: Option[String] = None
):
  val value: T = null.asInstanceOf[T]
  val propertyName: Option[String] = None

  def get(): T =
    println(s"Get g_object_get_property C function")
    value

  def set(new_value: T): Unit =
    if (propertyName.isEmpty) then return

    println(s"Set $new_value to g_object_set_property C function")
end DBusProperty
