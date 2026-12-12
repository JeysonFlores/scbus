package scbus

import zio.{Duration, Exit, Scope, ZIO, ZIOAppDefault}

/** Run in a private dbus-run-session with an external timeout to detect stalls.
  */
object PollingLifecycleTest extends ZIOAppDefault:
  private def cancelIdle = for
    runtime <- ZIO.runtime[Any]
    scope <- Scope.make
    bus <- ZIO.attemptBlocking(Connection.open(false, runtime, scope))
    // Cancel the poller before closing the connection, so close cannot wake it.
    _ <- (ZIO.sleep(Duration.fromMillis(50)) *> scope.close(Exit.unit))
      .ensuring(ZIO.attemptBlocking(bus.close()).orDie)
  yield ()

  private def closeSession(explicit: Boolean) = ZIO.scoped {
    for
      app <- DBusApplication.scoped
      bus <- ZIO.attemptBlocking(app.openSession())
      _ <- ZIO.attemptBlocking {
        val name = WellKnownName.literal("org.example.PollingLifecycle")
        bus.claimName(name).close()
        if explicit then
          bus.close()
          bus.close()
      }
    yield ()
  }

  def run = for
    _ <- ZIO.foreachDiscard(1 to 10)(_ => cancelIdle)
    _ <- ZIO.foreachDiscard(1 to 50)(i => closeSession(i % 2 == 0))
    _ <- ZIO.scoped {
      for
        app <- DBusApplication.scoped
        _ <- ZIO.attemptBlocking(app.openSession())
        _ <- ZIO.sleep(Duration.fromMillis(100))
        _ <- ZIO.attemptBlocking(System.gc())
      yield ()
    }
    _ <- ZIO.succeed(println("Polling lifecycle checks passed"))
  yield ()
