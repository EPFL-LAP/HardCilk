package Util

import chisel3._
import chisel3.util._

import chext.amba.axi4s
import axi4s.Casts._
import chext.elastic
import elastic.ConnectOp._
import elastic.TransformOp._

/** Configuration of [[TaggedRecordDemux]].
  *
  * @param widths
  *   data width of every output; the destination index of a record selects one
  * @param wBeat
  *   width of the input stream (the AIE PLIO width)
  * @param credits
  *   number of credit tags; they follow the output indices and have no payload
  */
case class TaggedRecordDemuxConfig(widths: Seq[Int], wBeat: Int = 128, credits: Int = 0) {
  require(widths.nonEmpty && credits >= 0, "TaggedRecordDemux needs at least one output")
  require(widths.forall(_ > 0), "TaggedRecordDemux output widths must be > 0")
  require(wBeat >= 32 && wBeat % 32 == 0, "TaggedRecordDemux beat width must be a multiple of 32")

  /** Payload beats of a record for each output. */
  val beats: Seq[Int] = widths.map(w => (w + wBeat - 1) / wBeat)
  val maxBeats: Int = beats.max
  val wRecord: Int = maxBeats * wBeat
  val wSelect: Int = log2Up(widths.length)
  val wBeatIdx: Int = log2Up(maxBeats) max 1
}

/** Splits one stream of tagged records into several streams of different widths.
  *
  * One AIE kernel output can carry records for several HardCilk ports this way.
  * A record on the input is:
  *
  *   - one header beat; bits [31:0] are the destination index, the rest is
  *     ignored;
  *   - `ceil(widths(dest) / wBeat)` payload beats. The first payload beat holds
  *     the least-significant bits of the output word, as a Vitis width
  *     converter would place them.
  *
  * A header with index `widths.length + c` is a credit record: it has no payload
  * and pulses `credit(c)`.
  *
  * A record whose destination index is out of range is dropped after one
  * payload beat (protocol error).
  *
  * The assembly buffer is a register written beat by beat, so the module
  * stores one record of the widest output and no more. Records leave through
  * a Chext `Demux`, selected by the stored destination index. The input is
  * stalled while a complete record waits for its output.
  */
class TaggedRecordDemux(cfg: TaggedRecordDemuxConfig) extends Module {
  import cfg._

  // The plain 128-bit form keeps its original name.
  override def desiredName: String = s"TaggedRecordDemux_${widths.mkString("_")}" +
    (if (wBeat == 128) "" else s"_b$wBeat") + (if (credits == 0) "" else s"_c$credits")

  val s_axis = IO(axi4s.Slave(axi4s.Config(wData = wBeat, onlyRV = true)))
  val m_axis = widths.map(w => IO(axi4s.Master(axi4s.Config(wData = w, onlyRV = true))))
  val credit = Seq.tabulate(credits)(i => IO(Output(Bool())).suggestName(s"credit_$i"))

  // Assembly state. These registers are written only below, beat by beat; this
  // primitive keeps one record buffer instead of an Arrival plus a record queue.
  private val inPayload = RegInit(false.B)
  private val full = RegInit(false.B)
  private val select = Reg(UInt(32.W))
  private val beatIdx = Reg(UInt(wBeatIdx.W))
  private val payload = Reg(Vec(maxBeats, UInt(wBeat.W)))

  private val lastBeatIdx = VecInit(beats.map(b => (b - 1).U(wBeatIdx.W)))
  private val selectValid = select < widths.length.U
  private val selectIdx = select(wSelect - 1, 0)

  private val source = s_axis.asLite
  source.ready := !full

  private val isCredit =
    if (credits == 0) false.B
    else source.bits(31, 0) >= widths.length.U && source.bits(31, 0) < (widths.length + credits).U
  credit.zipWithIndex.foreach { case (pulse, i) =>
    pulse := source.fire && !inPayload && source.bits(31, 0) === (widths.length + i).U
  }

  when(source.fire) {
    when(!inPayload) {
      select := source.bits(31, 0)
      beatIdx := 0.U
      inPayload := !isCredit
    }.otherwise {
      payload(beatIdx) := source.bits
      when(!selectValid || beatIdx === lastBeatIdx(selectIdx)) {
        inPayload := false.B
        full := true.B
      }.otherwise {
        beatIdx := beatIdx + 1.U
      }
    }
  }

  private val record = Wire(Irrevocable(UInt(wRecord.W)))
  record.valid := full && selectValid
  record.bits := payload.asUInt

  private val recordSelect = Wire(Irrevocable(UInt(wSelect.W)))
  recordSelect.valid := full && selectValid
  recordSelect.bits := selectIdx

  private val routed = Seq.fill(widths.length)(Wire(Irrevocable(UInt(wRecord.W))))
  if (widths.length == 1) {
    record :=> routed.head
    recordSelect.ready := true.B
  } else elastic.Demux(record, routed, recordSelect)

  routed.zip(m_axis).zip(widths).foreach { case ((r, m), w) =>
    r.transform[Bits](UInt(w.W)) { (in, out) => out := in(w - 1, 0) } :=> m.asLite
  }

  when(record.fire || (full && !selectValid)) {
    full := false.B
  }
}

/** Emits a standalone instance for RTL simulation. */
object TaggedRecordDemuxEmitter extends App {
  private val widths = if (args.nonEmpty) args.head.split(",").map(_.toInt).toSeq else Seq(64, 256, 512, 2048)
  private val targetDir = if (args.length > 1) args(1) else "output/TaggedRecordDemux"
  _root_.circt.stage.ChiselStage.emitSystemVerilogFile(
    new TaggedRecordDemux(TaggedRecordDemuxConfig(widths)),
    Array("--target-dir", targetDir),
    Array("--disable-all-randomization", "--lowering-options=disallowLocalVariables,disallowPackedArrays")
  )
}
