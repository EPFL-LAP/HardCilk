package aiehelpers
import chisel3._
import chisel3.util._

/** Flat simulation interface around the production input muxes and output demux. */
class V11FanInHarness(n: Int) extends Module {
  override def desiredName = s"V11FanInHarness_$n"
  val mode = IO(Input(UInt(2.W)))
  val valid = IO(Input(UInt(n.W)))
  val data = IO(Input(UInt((n*32).W)))
  val last = IO(Input(UInt(n.W)))
  val credits = IO(Input(UInt(n.W)))
  val ready = IO(Output(UInt(n.W)))
  val streamReady = IO(Output(UInt(n.W)))
  val outReady = IO(Input(Bool()))
  val outValid = IO(Output(Bool()))
  val outData = IO(Output(UInt(64.W)))
  val streamOutReady = IO(Input(Bool()))
  val streamOutValid = IO(Output(Bool()))
  val streamOutData = IO(Output(UInt(32.W)))
  val streamOutLast = IO(Output(Bool()))
  val demuxValid = IO(Input(Bool()))
  val demuxData = IO(Input(UInt(32.W)))
  val demuxLast = IO(Input(Bool()))
  val demuxReady = IO(Output(Bool()))
  val destReady = IO(Input(UInt(n.W)))
  val destValid = IO(Output(UInt(n.W)))
  val destData = IO(Output(UInt((n*64).W)))
  val malformed = IO(Output(Bool()))
  // Reverse IDs: exercises compiler IDs differing from logical lane indexes.
  val ids = (0 until n).map(i => 31-i).toVector
  val s = Module(new AiePacketMuxSingleCredit_Basic(AiePacketMuxSingle_Config(ids,32,creditCapacities=Vector.fill(n)(1),initialCredits=Vector.fill(n)(1))))
  val t = Module(new AiePacketMuxStreamCredit_Basic(AiePacketMuxStream_Config(ids,32,outputWidth=32,segmentBeats=4,creditCapacities=Vector.fill(n)(1),initialCredits=Vector.fill(n)(1))))
  val d = Module(new AiePacketDemuxSingle_Basic(AiePacketDemuxSingle_Config(ids,64)))
  for (i <- 0 until n) {
    s.packetIn(i).TVALID := valid(i) && mode === 0.U; s.packetIn(i).TDATA := data(32*i+31,32*i)
    s.creditReturn(i) := credits(i) && mode === 0.U
    t.packetIn(i).TVALID := valid(i) && mode === 1.U; t.packetIn(i).TDATA := data(32*i+31,32*i)
    t.packetIn(i).TLAST.get := last(i); t.packetIn(i).TKEEP.get := 15.U; t.packetIn(i).TSTRB.get := 15.U
    t.creditReturn(i) := credits(i) && mode === 1.U
    d.packetOut(i).TREADY := destReady(i)
  }
  ready := VecInit(s.packetIn.map(_.TREADY)).asUInt
  streamReady := VecInit(t.packetIn.map(_.TREADY)).asUInt
  s.packetOut.TREADY := outReady; outValid := s.packetOut.TVALID; outData := s.packetOut.TDATA
  t.packetOut.TREADY := streamOutReady; streamOutValid := t.packetOut.TVALID
  streamOutData := t.packetOut.TDATA; streamOutLast := t.packetOut.TLAST.get.asBool
  d.packetIn.TVALID := demuxValid; d.packetIn.TDATA := demuxData; d.packetIn.TLAST.get := demuxLast
  d.packetIn.TKEEP.get := 15.U; d.packetIn.TSTRB.get := 15.U
  demuxReady := d.packetIn.TREADY; malformed := d.malformed
  destValid := VecInit(d.packetOut.map(_.TVALID)).asUInt
  destData := Cat(d.packetOut.reverse.map(_.TDATA))
}
object V11FanInEmit extends App {
  val out = args(0)
  (2 to 32).foreach { n =>
    _root_.circt.stage.ChiselStage.emitSystemVerilogFile(new V11FanInHarness(n), Array("--target-dir",s"$out/f$n"))
  }
}
