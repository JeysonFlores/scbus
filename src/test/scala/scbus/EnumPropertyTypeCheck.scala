package scbus

import scala.compiletime.error
import scala.compiletime.testing.typeChecks

object EnumPropertyTypeCheck:
  inline def verify(): Unit =
    inline if typeChecks("""
      enum Payload derives Codec:
        case Empty
        case Data(value: Int)
      summon[Codec[Payload]]
    """) then error("An enum codec must reject parameterized cases")

    inline if typeChecks("""
      enum Collision derives Codec:
        case HTTPServer, HttpServer
      summon[Codec[Collision]]
    """) then error("An enum codec must reject duplicate wire names")

    inline if typeChecks("""
      enum Custom(val id: Int) derives Codec:
        case First extends Custom(1)
      summon[Codec[Custom]]
    """) then error("An enum codec must reject enum constructor parameters")

    inline if !typeChecks("""
      enum Basic:
        case HTTPServer, QuietOutput
      @DBusInterfaceName("org.example.EnumProperty")
      trait Contract extends DBusInterface:
        @DBusProperty(access = PropertyAccess.ReadOnly)
        def Mode: Basic
      InterfaceDef.derived[Contract]()
    """) then error("A basic enum should derive a D-Bus property codec")

    inline if typeChecks("""
      enum WithPayload:
        case Empty
        case Data(value: Int)
      @DBusInterfaceName("org.example.EnumProperty")
      trait Contract extends DBusInterface:
        @DBusProperty(access = PropertyAccess.ReadOnly)
        def Mode: WithPayload
      InterfaceDef.derived[Contract]()
    """) then error("An enum with a parameterized case should fail to derive")

    inline if typeChecks("""
      enum WithConstructor(val id: Int):
        case First extends WithConstructor(0)
      @DBusInterfaceName("org.example.EnumProperty")
      trait Contract extends DBusInterface:
        @DBusProperty(access = PropertyAccess.ReadOnly)
        def Mode: WithConstructor
      InterfaceDef.derived[Contract]()
    """) then error("An enum with constructor parameters should fail to derive")

    inline if typeChecks("""
      enum DuplicateNames:
        case HTTPServer, HttpServer
      @DBusInterfaceName("org.example.EnumProperty")
      trait Contract extends DBusInterface:
        @DBusProperty(access = PropertyAccess.ReadOnly)
        def Mode: DuplicateNames
      InterfaceDef.derived[Contract]()
    """) then
      error("Enum cases with duplicate snake_case names should fail to derive")

  this.verify()
