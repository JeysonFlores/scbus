# Supporting GLib and sd-bus in scbus

Supporting both GLib's GDBus and libsystemd's sd-bus is **highly feasible**. I would rate the architectural difficulty **7 out of 10**. The high-level API already separates much of the application code from the transport. The hardest part is removing the dependency on GVariant from serialization while preserving performance and correct memory management.

The goal is for users to select a backend with a single flag and run the same application code against either implementation.

## What can remain unchanged

- `DBusInterface` and its annotations
- Compile-time contract derivation
- Typed proxies
- Signal declarations and listeners
- Property declarations
- The public interfaces of `DBusApplication` and `DBusApp`
- User-facing data types
- Application-level ZIO integration

Existing examples should work identically with either backend.

## What needs refactoring

| Component | Difficulty | Work required |
|---|---|---|
| Native bindings | Low | Add Scala Native bindings for sd-bus. |
| Connection lifecycle | Medium | Account for differences in connection ownership and cleanup. |
| Event loop | Medium–high | Isolate polling, dispatch, wakeup and cancellation mechanisms. |
| Method invocation | Medium | Adapt message construction and reply handling. |
| Signal subscriptions | Medium | Translate subscriptions into each backend's registration and matching mechanisms. |
| Object registration | High | Export the same interface definitions through two different registration APIs. |
| Codec serialization | Very high | Remove direct dependencies on GVariant from shared codecs. |
| Memory management | High | Handle different reference-counting rules and message lifetimes. |
| Error handling | Medium | Map backend-specific failures to the existing error types. |

## Serialization is the biggest challenge

The current `Codec[A]` implementation depends on GLib's GVariant, which represents typed values as a tree. sd-bus exposes sequential message reading and writing, with explicit operations for entering and exiting containers.

A backend-independent codec could delegate those operations to a reader and writer.

```scala
trait Codec[A]:
  def signature: String
  def encode(writer: MessageWriter, value: A): Unit
  def decode(reader: MessageReader): A
```

Each backend would implement its own reader and writer. Shared codecs would describe how Scala values map to D-Bus types, including nested structures, dictionaries, arrays and variants.

This design determines how often the library allocates or copies data. It also needs clear ownership rules for values that outlive the message they came from. In particular, a stored `Variant` must remain usable after the original reply has been released.

## Recommended architecture

```text
              User application
                      │
             High-level scbus API
                      │
         Contracts, proxies and codecs
                      │
           Connection management
                      │
            Backend abstraction
              ┌───────┴───────┐
              │               │
        GLib backend     sd-bus backend
              │               │
            GDBus         libsystemd
```

The backend boundary would have four main responsibilities.

- `BusBackend` manages connections, registration and resource lifetimes.
- `MessageReader` decodes values from incoming messages.
- `MessageWriter` encodes values into outgoing messages.
- `EventLoop` handles polling, dispatch, wakeups and cancellation.

ZIO would continue to manage application lifecycle, structured concurrency and asynchronous handler execution.

## Backend selection

**Build-time selection is the recommended default for Scala Native.** It would allow applications to link only the selected backend, keeping binaries smaller and avoiding a dependency on both native libraries. It also meets the goal of switching backends without editing application code.

A proposed build flag could look like this.

```bash
sbt -Dscbus.backend=sdbus nativeLink
```

Runtime selection is also feasible. A proposed application-level API could look like this.

```scala
object PingServer extends DBusApp:
  override def backend = Backend.SdBus

  def start(app: DBusApplication): Unit =
    // Existing application code
    ???
```

Runtime selection would require a strategy for loading native dependencies on systems where only one library is installed. Both selection mechanisms are proposals.

## Recommended migration

1. Define backend-independent interfaces for connection management, serialization and event processing.
2. Move the current GLib implementation behind those interfaces.
3. Verify existing functionality and measure performance against the current GLib implementation.
4. Implement the sd-bus backend.
5. Run the same integration and interoperability tests against both backends.
6. Compare memory consumption, throughput and latency.

The existing compile-time derivation infrastructure makes this refactor practical. Migrating GLib first would let the project measure the cost of the new abstractions independently of differences between the two native libraries. The main risk is losing the performance and memory-management improvements already achieved in the current implementation.
