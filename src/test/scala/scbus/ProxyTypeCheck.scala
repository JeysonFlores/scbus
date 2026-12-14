package scbus

import scala.compiletime.error
import scala.compiletime.testing.typeChecks

@DBusInterfaceName("org.example.MemberNames")
trait MemberNames extends DBusInterface:
  @DBusMethod(out = "previous_count", name = "LegacyPing")
  def Ping(): Int

  @DBusProperty(access = PropertyAccess.ReadWrite)
  def Count: Int

  @DBusProperty(access = PropertyAccess.ReadWrite)
  def Count_=(value: Int): Unit

object ProxyTypeCheck:
  inline def verify(): Unit =
    inline if !typeChecks("""
      import scbus.{Connection, ObjectAddress, buildProxy}
      val bus = Option.empty[Connection].get
      val address = Option.empty[ObjectAddress].get
      val demo = bus.buildProxy[scbus.example.Demo](address) { on =>
        on.pong((count: Int, msg: String) => ())
      }
      val count: Int = demo.counter
      val previous: Int = demo.pingWithSender("hello")
    """) then
      error(
        "The annotated contract should produce a typed client and signal registration"
      )

    inline if !typeChecks("""
      import scbus.{Connection, ObjectAddress, Reply, buildProxy}
      val bus = Option.empty[Connection].get
      val address = Option.empty[ObjectAddress].get
      val proxy = bus.buildProxy[MemberNames](address)()
      val value: Int = proxy.Ping()
      proxy.Count = proxy.Count + value
      proxy.GetCountAsync(Option.empty[Reply[Int]].get)
      proxy.SetCountAsync(value, Option.empty[Reply[Unit]].get)
    """) then
      error(
        "Wire aliases and default names for property setter pairs should compile"
      )

    inline if typeChecks("""
      @DBusInterfaceName("org.example.DuplicateMethods")
      trait DuplicateMethods extends DBusInterface:
        @DBusMethod def ReadHTTPStatus(): Int
        @DBusMethod def readHttpStatus(): Int
      InterfaceDef.derived[DuplicateMethods]()
    """) then
      error("Method names that collide after snake_case conversion should fail")

    inline if typeChecks("""
      @DBusInterfaceName("org.example.InvalidOutputName")
      trait InvalidOutputName extends DBusInterface:
        @DBusMethod(out = "invalid-name") def count(): Int
      InterfaceDef.derived[InvalidOutputName]()
    """) then error("Invalid D-Bus output argument names should fail")

    inline if typeChecks("""
      @DBusInterfaceName("org.example.SingleResult")
      trait SingleResult extends DBusInterface:
        @DBusMethod def one(): DBusResults[Tuple1[Int]]
      InterfaceDef.derived[SingleResult]()
    """) then error("DBusResults should require multiple arguments")

    inline if typeChecks("""
      @DBusInterfaceName("org.example.ManyResults")
      trait ManyResults extends DBusInterface:
        @DBusMethod(out = "one") def pair(): DBusResults[(Int, Int)]
      InterfaceDef.derived[ManyResults]()
    """) then error("One output name cannot describe multiple arguments")

    inline if typeChecks("""
      @DBusInterfaceName("org.example.VoidOutputName")
      trait VoidOutputName extends DBusInterface:
        @DBusMethod(out = "result") def clear(): zio.Task[Unit]
      InterfaceDef.derived[VoidOutputName]()
    """) then error("Methods with no output arguments cannot name their output")

    inline if typeChecks("""
      import scbus.{Connection, ObjectAddress, buildProxy}
      val bus = Option.empty[Connection].get
      val address = Option.empty[ObjectAddress].get
      bus.buildProxy[scbus.example.Demo](address) { on =>
        on.pong((count: String, msg: Int) => ())
      }
    """) then
      error("Signal callbacks with reversed types should fail to compile")

  this.verify()
