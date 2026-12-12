/* Note: this attribute specifies the _interface_ name.  It
 * is called 'name =' for historical reasons.
 */
[DBus (name = "org.example.Demo")]
public class DemoServer : Object {

    private int counter;

    [DBus (name = "ping")]
    public int ping (string msg) {
        stdout.printf ("%s\n", msg);
        return counter++;
    }

    [DBus (name = "ping_with_signal")]
    public int ping_with_signal (string msg) {
        stdout.printf ("%s\n", msg);
        pong (counter, msg);
        return counter++;
    }

    /* A parameter of type GLib.BusName is not part of the D-Bus signature;
       it receives the sender's unique bus name. */
    [DBus (name = "ping_with_sender")]
    public int ping_with_sender (string msg, GLib.BusName sender) {
        stdout.printf ("%s, from: %s\n", msg, sender);
        return counter++;
    }

    [DBus (name = "ping_error")]
    public void ping_error () throws Error {
        throw new DemoError.SOME_ERROR ("There was an error!");
    }

    [DBus (name = "pong")]
    public signal void pong (int count, string msg);
}

[DBus (name = "org.example.DemoError")]
public errordomain DemoError
{
    SOME_ERROR
}

void on_bus_acquired (DBusConnection conn) {
    try {
        conn.register_object ("/org/example/demo", new DemoServer ());
    } catch (IOError e) {
        stderr.printf ("Could not register service\n");
    }
}

void main () {
    Bus.own_name (BusType.SESSION, "org.example.Demo", BusNameOwnerFlags.NONE,
                  on_bus_acquired,
                  () => {},
                  () => stderr.printf ("Could not acquire name\n"));

    new MainLoop ().run ();
}