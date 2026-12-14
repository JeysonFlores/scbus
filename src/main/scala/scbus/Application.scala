package scbus

import zio.{Runtime, Scope, Unsafe, ZEnvironment, ZIO, ZIOAppDefault}

trait Registration extends AutoCloseable

enum NameEvent:
  case Appeared(owner: UniqueName)
  case Vanished

enum DisconnectReason:
  case LocalClose
  case ConnectionLost

/** Opens connections that close with the application's ZIO scope. */
final class DBusApplication private[scbus] (
    runtime: Runtime[Any],
    scope: Scope,
    allowZIODebug: Boolean
):
  def openSession(): Connection = this.open(system = false)
  def openSystem(): Connection = this.open(system = true)

  private def open(system: Boolean): Connection =
    Unsafe.unsafe { implicit unsafe =>
      this.runtime.unsafe
        .run(
          ZIO
            .acquireRelease(
              ZIO
                .attempt(
                  Connection
                    .open(system, this.runtime, this.scope, this.allowZIODebug)
                )
            )(connection => ZIO.attemptBlocking(connection.close()).ignore)
            .provideEnvironment(ZEnvironment(this.scope))
        )
        .getOrThrowFiberFailure()
    }

object DBusApplication:
  /** Open an application with low-overhead handler dispatch. */
  def scoped: ZIO[Scope, Nothing, DBusApplication] =
    this.scoped(allowZIODebug = false)

  /** Allow incoming method and property handlers on this application's
    * connections to appear in ZIO fiber dumps when root tracking is enabled.
    * Enabling this can increase heap usage under sustained traffic.
    */
  def scoped(allowZIODebug: Boolean): ZIO[Scope, Nothing, DBusApplication] =
    for
      runtime <- ZIO.runtime[Any]
      scope <- ZIO.scope
    yield new DBusApplication(runtime, scope, allowZIODebug)

trait DBusApp extends ZIOAppDefault:
  /** Override to allow ZIO fiber dumps to include D-Bus handlers. */
  protected def allowZIODebug: Boolean = false

  def start(app: DBusApplication): Unit

  final def run = ZIO.scoped {
    DBusApplication
      .scoped(this.allowZIODebug)
      .flatMap(app => ZIO.attemptBlocking(this.start(app)) *> ZIO.never)
  }

final case class ExportBinding[A <: DBusInterface](
    service: A,
    definition: InterfaceDef[A]
):
  private[scbus] def erased: (DBusInterface, InterfaceDef[DBusInterface]) =
    (this.service, this.definition.asInstanceOf[InterfaceDef[DBusInterface]])
