package consumer

import scbus.*
import zio.{ZIO, ZIOAppDefault}

enum Mode derives Codec:
  case FastPath, SlowPath

final case class Payload(
    mode: Mode,
    data: Vector[(String, Map[UInt16, Vector[UInt8]])],
    flags: (Boolean, Short),
    numbers: (Long, Double),
    unsigned: (UInt32, UInt64),
    meta: (ObjectPath, Signature)
) derives Codec

@DBusInterfaceName("org.example.Codecs")
trait Echo extends DBusInterface:
  @DBusMethod def echo(value: Payload): Payload
  @DBusMethod def relay(value: Variant): Variant

final class Server extends Echo:
  def echo(value: Payload): Payload = value
  def relay(value: Variant): Variant = value

object Main extends ZIOAppDefault:
  def run = ZIO.scoped {
    DBusApplication.scoped.flatMap { app =>
      ZIO.attemptBlocking {
        val name = WellKnownName.literal("org.example.Codecs")
        val path = ObjectPath.literal("/org/example/Codecs")
        val server = app.openSession()
        server.`export`[Echo](path, new Server)
        server.claimName(name)
        val address = ObjectAddress(name, path)
        val proxy = app.openSession().buildProxy[Echo](address)()
        val value = Payload(
          Mode.FastPath,
          Vector(
            "Café" -> Map(UInt16(65535) -> Vector(UInt8(255))),
            "empty" -> Map.empty
          ),
          (true, Short.MinValue),
          (Long.MinValue, 1.25),
          (UInt32(0xffffffffL), UInt64((BigInt(1) << 64) - 1)),
          (path, Signature.literal("a{sv}"))
        )
        try
          assert(proxy.echo(value) == value)
          val reply = proxy.relay(Variant(value))
          server.close()
          assert(reply.as[Payload] == value)
          assert(reply.duplicate().as[Payload] == value)
          println("Consumer codec round trip passed")
        finally proxy.close()
      }
    }
  }
