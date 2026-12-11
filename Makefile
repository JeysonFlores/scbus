format:
	exec sbt -batch scalafmtAll scalafmtSbt

compile-release:
	exec sbt -batch "Test / compile" nativeLinkReleaseFast