package scbus.example

import scbus.*
import scala.concurrent.Promise
import zio.{Duration, ZIO, ZIOAppDefault}

object Main extends ZIOAppDefault:
  private val name = WellKnownName.literal("io.jeysonflores.linoidsync")
  private val path = ObjectPath.literal("/org/example/demo")

  def run = ZIO.scoped {
    for
      args <- getArgs
      app <- DBusApplication.scoped
      _ <- args.headOption match
        case Some("server") =>
          ZIO.attemptBlocking {
            val bus = app.openSession()
            bus.`export`[LinoidSyncServiceIface](path, new LinoidSyncServiceServer)
            bus.claimName(name)
            println("scbus server ready")
          } *> ZIO.never
        case Some("client") =>
          val pong = Promise[(Int, String)]()
          val showMultipleOfTen = args.contains("--multiple-of-ten")
          val message = "Scala ping with signal"
          ZIO.attemptBlocking {
            val bus = app.openSession()
            val address = ObjectAddress(name, path)
            val demo = demoProxy(bus, address, message, pong, showMultipleOfTen)

            println(s"Ping returned ${demo.ping("Scala ping")}")
            println(
              s"PingWithSender returned ${demo.pingWithSender("Scala ping with sender")}"
            )
            if showMultipleOfTen then
              val pingsUntilNextMultiple = 10 - Math.floorMod(demo.counter, 10)
              (1 to pingsUntilNextMultiple).foreach { _ =>
                demo.ping("Scala ping toward the next multiple of ten")
              }
            println(s"PingWithSignal returned ${demo.pingWithSignal(message)}")
            if args.contains("--counter") then
              println(s"Counter: ${demo.counter}")
              println(s"Output mode: ${demo.outputMode}")
          } *> ZIO
            .fromFuture(_ => pong.future)
            .timeoutFail(new IllegalStateException("No Pong signal received"))(
              Duration.fromSeconds(5)
            )
            .flatMap { (count, msg) =>
              ZIO.succeed(println(s"Pong $count: $msg"))
            }
        case _ =>
          ZIO.fail(
            new IllegalArgumentException(
              "Usage: scbus server|client [--counter] [--multiple-of-ten]"
            )
          )
    yield ()
  }
