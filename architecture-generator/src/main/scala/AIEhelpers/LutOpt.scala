package aiehelpers

/** Experimental PL-area options for AIE PE I/O, selected at generation time.
  *
  * Set HARDCILK_LUTOPT to a comma-separated list. Unset means the original
  * design. Flags:
  *   - bram_single: deep ReadSingle buffers (512-entry request and result
  *     FIFOs, 256-beat R buffer) in synchronous-read (BRAM) storage, instead of
  *     the default 16 entries.
  *   - bram_rbuf: ReadStream's 256-entry R response buffer uses synchronous-read
  *     storage, so synthesis can place it in block RAM instead of LUTRAM.
  *   - merge_wb: each AIE PE's read master (AR/R only) and its argument
  *     write-back buffer (AW/W/B only) share one exported AXI master.
  *   - splitter_lean: no 2-entry input queue in StreamSplitter (its per-lane
  *     output queues and the upstream packet-demux queues remain).
  *
  * smallbuf and group_readers are accepted for old scripts but do nothing:
  * both are the default design now.
  */
object LutOpt {
  private val requested: Set[String] =
    sys.env.getOrElse("HARDCILK_LUTOPT", "").split(",").map(_.trim).filter(_.nonEmpty).toSet

  val flags: Set[String] = requested

  private val known = Set("smallbuf", "bram_single", "group_readers", "bram_rbuf", "merge_wb", "splitter_lean")
  require((flags -- known).isEmpty, s"Unknown HARDCILK_LUTOPT flags: ${(flags -- known).mkString(",")}")
  require(!(flags("smallbuf") && flags("bram_single")), "smallbuf and bram_single are alternatives")
  if (flags.nonEmpty) println(s"[LutOpt] enabled: ${flags.toSeq.sorted.mkString(",")}")

  def enabled(flag: String): Boolean = {
    require(known(flag), s"Unknown LutOpt flag $flag")
    flags(flag)
  }
}
