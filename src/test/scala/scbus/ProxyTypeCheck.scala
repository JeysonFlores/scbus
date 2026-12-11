package scbus

import scala.compiletime.error
import scala.compiletime.testing.typeChecks

@DBusInterfaceName("org.example.MemberNames")
trait MemberNames extends DBusInterface:
  @DBusMethod("LegacyPing")
  def Ping(): Int

  @DBusProperty(access = ReadWrite)
  def Count: Int

  @DBusProperty(access = ReadWrite)
  def Count_=(value: Int): Unit

object ProxyTypeCheck:
  inline def verify(): Unit =
    inline if !typeChecks("""
      import scbus.*
      val bus = Option.empty[Connection].get
      val address = Option.empty[ObjectAddress].get
      val demo = bus.buildProxy[scbus.example.Demo](address) { on =>
        on.Pong((count: Int, msg: String) => ())
      }
      val count: Int = demo.Counter
      val previous: Int = demo.PingWithSender("hello")
    """) then
      error(
        "The annotated contract should produce a typed client and signal registration"
      )

    inline if !typeChecks("""
      import scbus.*
      val bus = Option.empty[Connection].get
      val address = Option.empty[ObjectAddress].get
      val proxy = bus.buildProxy[MemberNames](address)()
      val value: Int = proxy.Ping()
      proxy.Count = proxy.Count + value
    """) then
      error(
        "Wire aliases and default names for property setter pairs should compile"
      )

    inline if typeChecks("""
      import scbus.*
      val bus = Option.empty[Connection].get
      val address = Option.empty[ObjectAddress].get
      bus.buildProxy[scbus.example.Demo](address) { on =>
        on.Pong((count: String, msg: Int) => ())
      }
    """) then
      error("Signal callbacks with reversed types should fail to compile")

  verify()
