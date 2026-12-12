package scbus

import zio.{Fiber, FiberId, RuntimeFlag, RuntimeFlags, Task, ZIO, ZIOAppDefault}

@DBusInterfaceName("org.example.Visibility")
trait VisibilityService extends DBusInterface:
  @DBusMethod
  def visible(): Task[Boolean]

/** Run under dbus-run-session so the test owns a private bus. */
object HandlerVisibilityTest extends ZIOAppDefault:
  private val interface = "org.example.Visibility"
  private val normalName = WellKnownName.literal(interface)
  private val debugName = WellKnownName.literal(interface + ".Debug")
  private val path = ObjectPath.literal("/org/example/Visibility")

  private class Service(appRoot: FiberId, tracking: Boolean)
      extends VisibilityService:
    def visible(): Task[Boolean] = for
      flags <- ZIO.runtimeFlags
      handler <- ZIO.fiberId
      child <- ZIO.never.forkDaemon
      ids <- Fiber.roots.map(_.map(_.id)).ensuring(child.interrupt)
    yield
      assert(RuntimeFlags.fiberRoots(flags) == tracking)
      assert(ids.contains(appRoot) == tracking)
      assert(ids.contains(child.id) == tracking)
      ids.contains(handler)

  private def check(tracking: Boolean) = ZIO.scoped {
    val flag = RuntimeFlag.FiberRoots
    for
      _ <- ZIO.withRuntimeFlagsScoped(
        if tracking then RuntimeFlags.enable(flag)
        else RuntimeFlags.disable(flag)
      )
      root <- ZIO.never.forkScoped
      app <- DBusApplication.scoped
      debugApp <- DBusApplication.scoped(allowZIODebug = true)
      server <- ZIO.attemptBlocking(app.openSession())
      debugServer <- ZIO.attemptBlocking(debugApp.openSession())
      client <- ZIO.attemptBlocking(app.openSession())
      _ <- ZIO.attemptBlocking {
        server.`export`[VisibilityService](path, new Service(root.id, tracking))
        server.claimName(normalName)
        debugServer
          .`export`[VisibilityService](path, new Service(root.id, tracking))
        debugServer.claimName(debugName)
        for name <- List(normalName, debugName, normalName) do
          val debug = name == debugName
          val visible = client.call(
            ObjectAddress(name, path),
            interface,
            "visible",
            Arguments.empty,
            (),
            Arguments.one[Boolean]
          )
          assert(
            visible == (debug && tracking),
            s"tracking=$tracking debug=$debug visible=$visible"
          )
      }
    yield ()
  }

  def run = for
    _ <- check(true)
    _ <- check(false)
    _ <- ZIO.succeed(println("Handler visibility checks passed"))
  yield ()
