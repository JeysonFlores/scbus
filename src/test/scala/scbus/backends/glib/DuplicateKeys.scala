package scbus

private[scbus] object DuplicateKeys:
  def check(writer: UnixFD): Unit =
    // Build the wire dictionary directly since a Scala Map cannot repeat keys.
    MessageFDs.scoped() { lists =>
      val index = lists.append(writer)
      for descriptorKey <- Vector(false, true) do
        val signature = if descriptorKey then "a{hh}" else "a{sh}"
        val dictionary = NativeValue.build(signature) { builder =>
          for _ <- 1 to 2 do
            val key =
              if descriptorKey then
                Native.g_variant_ref_sink(Native.g_variant_new_handle(index))
              else summon[Codec[String]].encode("same")
            NativeValue.release(key) { k =>
              Native.g_variant_builder_add_value(
                builder,
                Native.g_variant_new_dict_entry(
                  k,
                  Native.g_variant_new_handle(index)
                )
              )
            }
        }
        NativeValue.release(dictionary) { body =>
          MessageFDs.scoped(Native.g_object_ref(lists.outgoing)) { incoming =>
            val snapshot =
              MessageFDs.usingLists(incoming)(Variant.fromNative(body))
            try
              if descriptorKey then snapshot.as[Map[UnixFD, UnixFD]]
              else snapshot.as[Map[String, UnixFD]]
              assert(false, "Accepted duplicate dictionary keys")
            catch
              case e: DBusException =>
                assert(
                  e.error == DBusError.Decoding("Duplicate dictionary key")
                )
            finally snapshot.close()
          }
        }
    }
