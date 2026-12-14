package scbus

private[scbus] object DuplicateKeys:
  def check(writer: UnixFD): Unit =
    for descriptorKey <- Vector(false, true) do
      val fields = if descriptorKey then "hh" else "sh"
      val snapshot = Variant.snapshot(Signature.literal(s"a{$fields}")) { out =>
        out.container('a', s"{$fields}") {
          for _ <- 1 to 2 do
            out.container('e', fields) {
              if descriptorKey then out.number('h', writer.value.toLong)
              else out.string('s', "same")
              out.number('h', writer.value.toLong)
            }
        }
      }
      try
        if descriptorKey then snapshot.as[Map[UnixFD, UnixFD]]
        else snapshot.as[Map[String, UnixFD]]
        assert(false, "Accepted duplicate dictionary keys")
      catch
        case e: DBusException =>
          assert(e.error == DBusError.Decoding("Duplicate dictionary key"))
      finally snapshot.close()
