format:
	exec sbt -batch scalafmtAll scalafmtSbt

compile-release:
	exec sbt -batch "Test / compile" nativeLinkReleaseFast

doc:
	exec sbt -batch doc