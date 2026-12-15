#!/usr/bin/env bash
set -euo pipefail

if [[ ${1:-} != --inside-bus ]]; then
  if (( $# < 1 || $# > 2 )); then
    echo "Usage: $0 /path/to/server-binary [client-binary]" >&2
    exit 2
  fi
  config=$(mktemp)
  trap 'rm -f "$config"' EXIT
  cat >"$config" <<'CONFIG'
<busconfig>
  <type>session</type>
  <listen>unix:tmpdir=/tmp</listen>
  <policy context="default">
    <allow send_destination="*"/>
    <allow receive_sender="*"/>
    <allow own="*"/>
  </policy>
</busconfig>
CONFIG
  dbus-run-session --config-file="$config" -- bash "$0" --inside-bus "$@"
  exit
fi

binary=$2
client_binary=${3:-$binary}
destination=org.example.Demo
path=/org/example/demo
directory=$(mktemp -d)
server=
stop_server() {
  if [[ -n "$server" ]]; then
    kill "$server" 2>/dev/null || true
    wait "$server" 2>/dev/null || true
    server=
  fi
}
cleanup() {
  stop_server
  rm -rf "$directory"
}
trap cleanup EXIT

gcall() {
  gdbus call --session --dest "$destination" --object-path "$path" --method "$@"
}

start_server() {
  "$@" >"$directory/server.log" 2>&1 &
  server=$!
  for ((attempt = 0; attempt < 100; attempt++)); do
    if gdbus introspect --session --dest "$destination" --object-path "$path" \
        >"$directory/introspection" 2>/dev/null; then
      return
    fi
    if ! kill -0 "$server" 2>/dev/null; then break; fi
    sleep 0.05
  done
  cat "$directory/server.log" >&2
  return 1
}

check_scala_client() {
  "$client_binary" client "$@" >"$directory/client.log" 2>&1 || {
    cat "$directory/client.log" >&2
    return 1
  }
  rg -q 'Ping returned 0$' "$directory/client.log"
  rg -q 'PingWithSender returned 1$' "$directory/client.log"
  rg -q 'PingWithSignal returned 2$' "$directory/client.log"
  rg -q 'Pong 2: Scala ping with signal$' "$directory/client.log"
}

start_server "$binary" server
rg -q 'interface org.example.Demo' "$directory/introspection"
rg -q 'ping_with_sender\(in  s message_text,' "$directory/introspection"
rg -A1 'ping_with_sender\(' "$directory/introspection" | rg -q 'out i reply_count\)'
rg -A1 'ping_with_signal\(' "$directory/introspection" | rg -q 'out i arg_1\)'
rg -q 'pong\(i count,' "$directory/introspection"
rg -q 'readonly i counter' "$directory/introspection"
rg -q 'readwrite s output_mode' "$directory/introspection"
rg -qx '\(<0>,\)' <<<"$(gcall org.freedesktop.DBus.Properties.Get "$destination" counter)"

check_scala_client --counter
rg -qx 'Counter: 3' "$directory/client.log"
rg -qx 'Output mode: NormalOutput' "$directory/client.log"
rg -Fxq "(<'normal_output'>,)" <<<"$(gcall org.freedesktop.DBus.Properties.Get "$destination" output_mode)"
gcall org.freedesktop.DBus.Properties.Set "$destination" output_mode "<'quiet_output'>" >/dev/null
rg -Fxq "(<'quiet_output'>,)" <<<"$(gcall org.freedesktop.DBus.Properties.Get "$destination" output_mode)"
if gcall org.freedesktop.DBus.Properties.Set "$destination" output_mode "<'unknown_output'>" >"$directory/error" 2>&1; then
  echo "Unknown enum value was accepted" >&2
  exit 1
fi
rg -q 'org.freedesktop.DBus.Error.InvalidArgs' "$directory/error"
rg -Fxq "(<'quiet_output'>,)" <<<"$(gcall org.freedesktop.DBus.Properties.Get "$destination" output_mode)"
gcall org.freedesktop.DBus.Properties.Set "$destination" output_mode "<'normal_output'>" >/dev/null
rg -qx '\(<3>,\)' <<<"$(gcall org.freedesktop.DBus.Properties.Get "$destination" counter)"
rg -q "'counter': <3>" <<<"$(gcall org.freedesktop.DBus.Properties.GetAll "$destination")"
rg -q 'Scala ping with sender, from: :[0-9]+\.[0-9]+' "$directory/server.log"
if gcall org.example.Demo.ping_error >"$directory/error" 2>&1; then
  echo "ping_error returned successfully" >&2
  exit 1
fi
rg -q 'org.example.DemoError.SomeError' "$directory/error"
echo "Scala Native client, server and gdbus checks passed."

samples=$(cd "$(dirname "$0")/../samples" && pwd)
if command -v valac >/dev/null && [[ -f "$samples/server.vala" && -f "$samples/client.vala" ]]; then
  valac --pkg gio-2.0 --directory="$directory" -o vala-server "$samples/server.vala"
  valac --pkg gio-2.0 --directory="$directory" -o vala-client "$samples/client.vala"
  "$directory/vala-client" >"$directory/vala-client.log" 2>&1
  rg -q 'Got pong 5 ' "$directory/vala-client.log"
  stop_server
  start_server "$directory/vala-server"
  check_scala_client
  echo "Scala and Vala clients and servers interoperated in both directions."
fi

stop_server
start_server "$binary" server
rg -q 'counter_multiple_of_ten\(i count\)' "$directory/introspection"
if rg -q 'counter_milestone\(' "$directory/introspection"; then
  echo "The Scala field name leaked into D-Bus introspection" >&2
  exit 1
fi
"$client_binary" client --multiple-of-ten --counter >"$directory/client.log" 2>&1 || {
  cat "$directory/client.log" >&2
  exit 1
}
rg -qx 'Counter reached 10' "$directory/client.log"
rg -qx 'Pong 10: Scala ping with signal' "$directory/client.log"
rg -qx 'Counter: 11' "$directory/client.log"
echo "The client received counter_multiple_of_ten and continued until pong."
