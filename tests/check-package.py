"""Check backend isolation for a Scala Native Maven artifact and its sources."""
from pathlib import Path
import sys
from zipfile import ZipFile


def verify(binary):
    sd = binary.name.startswith("scbus-sdbus_native")
    selected, other = ("libsystemd", "glib") if sd else ("glib", "libsystemd")
    expected = "scbus/middleware/SdBus$.nir" if sd else "scbus/middleware/GDBus$.nir"
    forbidden = ("scbus/middleware/GDBus", "scbus/Native$.nir", "scbus/Native.nir") if sd else (
        "scbus/middleware/SdBus", "scbus/SdMessage", "scbus/MessageInput"
    )
    sources = binary.with_name(binary.stem + "-sources.jar")
    for jar in (binary, sources):
        with ZipFile(jar) as archive:
            entries = set(archive.namelist())
        native = {name for name in entries if name.endswith(".c")}
        adapter = "sdbus.c" if sd else "scbus.c"
        if native != {f"scala-native/{selected}/{adapter}"}:
            raise ValueError(f"{jar} has unexpected native resources: {native}")
        required = {expected, "scbus/Codec.nir"} if jar == binary else {
            f"scbus/backends/{selected}/Codecs.scala"
        }
        if required - entries:
            raise ValueError(f"{jar} is missing {required - entries}")
        for name in entries:
            if f"/{other}/" in name or name.startswith(forbidden + ("scbus/example/",)):
                raise ValueError(f"{jar} contains {name}")
    print(f"Verified {binary.name} and its sources")


if len(sys.argv) < 2:
    sys.exit("Pass one or more binary JAR paths")
for path in sys.argv[1:]:
    verify(Path(path))
