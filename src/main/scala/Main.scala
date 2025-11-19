
package com.github.jeysonflores.scbus

import com.github.jeysonflores.scbus.domain.DBusSignal

@main
def main(): Unit =
    class Product(id: Int, name: String):
      def wanabi(x: Int): Int = x + 1
    end Product

    val my_signal = DBusSignal[String]()
    val p = Product(1, "Widget")
    val names = getMembersName(my_signal) // Evaluated at compile time
    println(s"Compile-time members: $names") //TIP To <b>Run</b> code, press <shortcut actionId="Run"/> or click the <icon src="AllIcons.Actions.Execute"/> icon in the gutter.
