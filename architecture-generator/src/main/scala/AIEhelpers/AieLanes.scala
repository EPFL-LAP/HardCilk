package aiehelpers

import chisel3._
import chisel3.util.{Cat, PriorityEncoder, Queue, log2Ceil, log2Up}

import chext.{elasticnew => e}
import e.ConnectOp._
import chext.amba.axi4
import axi4.Ops._
import chext.amba.axi4s
import axi4s.Casts._

/* PL side of AIE lanes.
 *
 * A lane is one copy of a PE's AIE pipeline. A HardCilk PE with `duplicate: d`
 * owns d lanes. These modules connect the PE's single set of HardCilk ports to
 * its lanes, over PLIOs that several lanes (and several ports of one kernel)
 * may share. All shared PLIOs are 32 bits wide, so every beat is one word.
 */

/** Sends each record to one of n lanes that has room for it.
  *
  * Used when the lanes of a PE do not all sit behind one packet mux.
  */
class LaneDistributor(width: Int, n: Int) extends Module {
  override def desiredName: String = s"LaneDistributor_${width}_$n"
  require(n >= 2)

  val source = IO(axi4s.Slave(axi4s.Config(wData = width, onlyRV = true)))
  val sinks = IO(Vec(n, axi4s.Master(axi4s.Config(wData = width, onlyRV = true))))

  // A lane register is free before it is chosen, so readiness never depends on
  // the AIE side in the same cycle.
  private val lanes = sinks.map(sink => e.SinkBuffer(sink.asLite, 1))
  private val choice = e.Chooser.rr(VecInit(lanes.map(_.ready)), source.asLite.valid)

  source.asLite.ready := VecInit(lanes.map(_.ready))(choice)
  lanes.zipWithIndex.foreach { case (lane, i) =>
    lane.valid := source.asLite.valid && choice === i.U
    lane.bits := source.asLite.bits
  }
}

/** Fixed-record PL-to-AIE packet mux in which an input owns several lanes.
  *
  * Input i owns lanes [i*lanesPerInput, (i+1)*lanesPerInput) and its records go
  * to any of them that has a credit, in turn. The output is a 32-bit packet:
  * header, then the record low word first.
  */
class AiePacketMuxAnyLane(
    packetIds: Seq[Int],
    lanesPerInput: Int,
    dataWidth: Int,
    creditsPerLane: Int
) extends Module {
  private val laneCount = packetIds.length
  require(laneCount >= 1 && laneCount <= 32 && laneCount % lanesPerInput == 0)
  require(packetIds.distinct.length == laneCount && packetIds.forall(id => id >= 0 && id < 32))
  require(dataWidth > 0 && dataWidth % 32 == 0)

  private val inputCount = laneCount / lanesPerInput
  override def desiredName: String =
    s"AiePacketMuxAnyLane_${laneCount}_${lanesPerInput}_${dataWidth}_c${creditsPerLane}_i${packetIds.mkString("_")}"

  val packetIn = IO(Vec(inputCount, axi4s.Slave(axi4s.Config(wData = dataWidth, onlyRV = true))))
  val packetOut = IO(axi4s.Master(axi4s.Config(wData = 32)))
  val creditReturn = IO(Input(Vec(laneCount, Bool())))

  private val counters = Module(new V5CreditCounter(
    Seq.fill(laneCount)(creditsPerLane), Seq.fill(laneCount)(creditsPerLane)))
  counters.replenish := creditReturn

  private val wordCount = dataWidth / 32 + 1
  private val genPacket = Vec(wordCount, UInt(32.W))
  private val ids = VecInit(packetIds.map(_.U(5.W)))

  private val ewireAddressed = packetIn.zipWithIndex.map { case (source, input) =>
    // Reserve a lane before the record leaves. The reservation takes the credit,
    // so a chosen lane always has room for the whole record.
    val ewireFreeLane = e.EWire(UInt(log2Up(laneCount).W))
    val first = input * lanesPerInput
    val available = VecInit(Seq.tabulate(lanesPerInput)(j => counters.available(first + j)))
    val choice =
      if (lanesPerInput == 1) 0.U(1.W) else e.Chooser.rr(available, ewireFreeLane.ready)
    ewireFreeLane.valid := available.asUInt.orR && !reset.asBool
    ewireFreeLane.bits := first.U +& choice
    for (j <- 0 until lanesPerInput)
      counters.consume(first + j) := ewireFreeLane.fire && choice === j.U

    val ewirePacket = e.EWire(genPacket)
    new e.Join(ewirePacket) {
      private val record = join(e.SourceBuffer(source.asLite, 1))
      private val lane = join(e.SourceBuffer(ewireFreeLane, 1))
      out := Cat(record, AiePacketHeader(ids(lane))).asTypeOf(genPacket)
    }
    ewirePacket
  }

  private val ewireSelected = e.EWire(genPacket)
  if (inputCount == 1) ewireAddressed.head :=> ewireSelected
  else e.Arbiter(ewireAddressed, ewireSelected, e.Chooser.rr)

  private val wIndex = log2Ceil(wordCount + 1)
  new e.Repeat(ewireSelected, packetOut.asFull, wIndex) {
    len { _ => wordCount.U }
    outExplicit { (in, index, _, last, out) =>
      out := 0.U.asTypeOf(out)
      out.data := in(index(log2Up(wordCount) - 1, 0))
      out.strobe := "hf".U
      out.keep := "hf".U
      out.last := last
    }
  }
}

/** Merges TLAST-delimited packet streams without interleaving packets. */
class AiePacketMerge(n: Int) extends Module {
  override def desiredName: String = s"AiePacketMerge_$n"
  require(n >= 2)

  val sources = IO(Vec(n, axi4s.Slave(axi4s.Config(wData = 32))))
  val sink = IO(axi4s.Master(axi4s.Config(wData = 32)))

  private val inPacket = RegInit(false.B)
  private val current = RegInit(0.U(log2Ceil(n).W))
  private val valids = VecInit(sources.map(_.asFull.valid))
  private val candidate =
    e.Chooser.rr(VecInit(valids.map(_ && !inPacket)), sink.asFull.ready && !inPacket)
  private val select = Mux(inPacket, current, candidate)

  sink.asFull.valid := valids(select)
  sink.asFull.bits := VecInit(sources.map(_.asFull.bits))(select)
  sources.zipWithIndex.foreach { case (source, i) =>
    source.asFull.ready := sink.asFull.ready && select === i.U
  }
  when(sink.asFull.fire) {
    inPacket := !sink.asFull.bits.last.asBool
    current := select
  }
}

/** Splits a 32-bit AIE-to-PL packet stream into one word stream per packet ID.
  *
  * The header is removed. TLAST only ends the packet; the record format inside a
  * packet is the consumer's (TaggedRecordDemux). A packet with a bad header or an
  * unknown ID is dropped and sets `malformed`.
  */
class AiePacketRouter(packetIds: Seq[Int], fifoWords: Int = 16) extends Module {
  private val n = packetIds.length
  override def desiredName: String = s"AiePacketRouter_${n}_i${packetIds.mkString("_")}"
  require(n >= 2 && n <= 32 && packetIds.distinct.length == n && packetIds.forall(id => id >= 0 && id < 32))

  val packetIn = IO(axi4s.Slave(axi4s.Config(wData = 32)))
  val wordsOut = IO(Vec(n, axi4s.Master(axi4s.Config(wData = 32, onlyRV = true))))
  val malformed = IO(Output(Bool()))

  private val lanes = wordsOut.map(sink => e.SinkBuffer(sink.asLite, fifoWords))

  private val inPacket = RegInit(false.B)
  private val dropping = RegInit(false.B)
  private val target = RegInit(0.U(log2Ceil(n).W))
  private val bad = RegInit(false.B)
  malformed := bad

  private val input = packetIn.asFull
  private val last = input.bits.last.asBool
  private val matching = VecInit(packetIds.map(id => input.bits.data(4, 0) === id.U))
  // Bits 27:16 hold the source tile, which the PL does not check.
  private val goodHeader = input.bits.data(30, 28) === 0.U && input.bits.data(15, 5) === 0.U &&
    input.bits.data.xorR && matching.asUInt.orR && input.bits.keep === "hf".U && !last

  input.ready := !reset.asBool && (!inPacket || dropping || VecInit(lanes.map(_.ready))(target))
  lanes.zipWithIndex.foreach { case (lane, i) =>
    lane.valid := !reset.asBool && input.valid && inPacket && !dropping && target === i.U
    lane.bits := input.bits.data
  }

  when(input.fire) {
    inPacket := !last
    when(!inPacket) {
      target := PriorityEncoder(matching)
      dropping := !goodHeader
      when(!goodHeader) { bad := true.B }
    }
  }
  assert(!bad, "AIE packet with a bad header or an unknown packet ID")
}

/** A piece of a lane's read request, small enough for the lane's response buffer. */
class LaneReadChunk extends Bundle {
  val address = UInt(64.W)
  val length = UInt(32.W)
  val last = Bool()
}

/** One read engine used by several lanes of a PE.
  *
  * Every lane has its own response buffer and a request starts only when its
  * whole response fits there. The engine can therefore always deliver, and a
  * lane that stops reading never blocks the others. Long stream requests are cut
  * into chunks of at most `chunkBeats` elements; only the final chunk carries
  * TLAST. `engine` is the request/result side of a ReadSingle or ReadStream.
  */
class SharedReadEngine(lanes: Int, dataWidth: Int, streamMode: Boolean) extends Module {
  override def desiredName: String =
    s"SharedReadEngine_${lanes}_${dataWidth}_${if (streamMode) "stream" else "single"}"
  require(lanes >= 2)

  private val chunkBeats = if (streamMode) 32 else 1
  private val bufferBeats = if (streamMode) 64 else 16
  private val taskCfg =
    if (streamMode) ReadStream_Config(dataWidth = dataWidth).inputCfg
    else ReadSingle_Config(dataWidth = dataWidth).inputCfg
  private val resultCfg = axi4s.Config(wData = dataWidth)

  val sourceTask = IO(Vec(lanes, axi4s.Slave(taskCfg)))
  val sinkResult = IO(Vec(lanes, axi4s.Master(resultCfg)))
  val engineTask = IO(axi4s.Master(taskCfg))
  val engineResult = IO(axi4s.Slave(resultCfg))

  private class ChunkTag extends Bundle {
    val lane = UInt(log2Up(lanes).W)
    val last = Bool()
  }

  // Free response-buffer entries of each lane.
  private val free = RegInit(VecInit(Seq.fill(lanes)(bufferBeats.U(log2Ceil(bufferBeats + 1).W))))
  private val taken = Wire(Vec(lanes, UInt(free.head.getWidth.W)))
  private val released = Wire(Vec(lanes, Bool()))
  free.zipWithIndex.foreach { case (count, i) => count := count - taken(i) + released(i) }

  private val ewireAdmitted = sourceTask.zipWithIndex.map { case (source, lane) =>
    val ewireRequest = e.EWire(new LaneReadChunk)
    new e.Transform(source.asLite, e.SinkBuffer(ewireRequest, 2)) {
      out.address := in(63, 0)
      out.length := (if (streamMode) in(95, 64) else 1.U)
      out.last := true.B
    }

    val ewireChunk = e.EWire(new LaneReadChunk)
    if (streamMode) cutIntoChunks(ewireRequest, ewireChunk)
    else ewireRequest :=> ewireChunk

    val ewireAdmitted = e.EWire(new LaneReadChunk)
    new e.Stall(ewireChunk, ewireAdmitted) {
      out := in
      // `free` only grows until this chunk itself takes its entries.
      cond { free(lane) < in.length }
    }
    taken(lane) := Mux(ewireAdmitted.fire, ewireAdmitted.bits.length, 0.U)
    ewireAdmitted
  }

  private val ewireNext = e.EWire(new LaneReadChunk)
  private val ewireNextLane = e.EWire(UInt(log2Up(lanes).W))
  e.Arbiter(ewireAdmitted, ewireNext, e.Chooser.rr, select = Some(ewireNextLane))

  private val ewireTag = e.EWire(new ChunkTag)
  private val ewireChunkLast = e.EWire(Bool())
  new e.Fork(ewireNext) {
    fork {
      (if (streamMode) Cat(0.U(32.W), in.length, in.address) else in.address): Bits
    } :=> engineTask.asLite
    fork { in.last } :=> ewireChunkLast
  }
  new e.Join(e.SinkBuffer(ewireTag, 32)) {
    out.lane := join(ewireNextLane)
    out.last := join(ewireChunkLast)
  }

  // Responses return in request order.
  private val result = engineResult.asFull
  private val buffers = Seq.fill(lanes)(Module(new Queue(chiselTypeOf(result.bits), bufferBeats)))
  buffers.zipWithIndex.foreach { case (buffer, i) =>
    buffer.io.enq.valid := result.valid && ewireTag.valid && ewireTag.bits.lane === i.U
    buffer.io.enq.bits := result.bits
    buffer.io.enq.bits.last := result.bits.last.asBool && ewireTag.bits.last
    buffer.io.deq :=> sinkResult(i).asFull
    released(i) := buffer.io.deq.fire
    assert(!buffer.io.enq.valid || buffer.io.enq.ready, "response without a reserved entry")
  }
  result.ready := ewireTag.valid
  ewireTag.ready := result.fire && result.bits.last.asBool

  private def cutIntoChunks(
      source: e.Interface[LaneReadChunk],
      sink: e.Interface[LaneReadChunk]
  ): Unit = {
    val done = RegInit(0.U(32.W))
    val left = source.bits.length - done
    new e.Transducer(source, sink) {
      out.address := in.address + (done << log2Ceil(dataWidth / 8))
      out.length := Mux(left > chunkBeats.U, chunkBeats.U, left)
      out.last := left <= chunkBeats.U
      packet {
        when(left === 0.U) { // empty reads have no response
          consume {}
        }.elsewhen(left > chunkBeats.U) {
          produce { done := done + chunkBeats.U }
        }.otherwise {
          accept { done := 0.U }
        }
      }
    }
  }
}

/** Reduces the IDs of merged AXI masters to `AxiInOrder.idBits` bits.
  *
  * Merging the lanes of a PE produces more ID bits than the HBM side takes. It
  * would reduce them with a serializer of four outstanding requests per ID, which
  * all lanes together would have to share. Here master i (ID i) uses the new ID
  * `idOf(i)`; responses of one new ID return in request order. Every reader
  * reserves its response space before it asks (ResponseBuffer), so waiting for an
  * earlier response cannot block.
  */
class AxiInOrder(slaveCfg: axi4.Config, idOf: Seq[Int], outstanding: Int = 32) extends Module {
  import AxiInOrder.{idBits, idCount}
  override def desiredName: String = s"AxiInOrder_${slaveCfg.wData}_i${idOf.mkString}"
  require(slaveCfg.wId > idBits && slaveCfg.read && slaveCfg.write && idOf.forall(_ < idCount))

  val s_axi = IO(axi4.full.Slave(slaveCfg))
  val m_axi = IO(axi4.full.Master(slaveCfg.copy(wId = idBits)))

  private val newId = VecInit(idOf.map(_.U(idBits.W)))

  /** Remembers the original IDs behind each new ID. */
  private class IdQueues {
    val push = e.EWire(UInt(slaveCfg.wId.W))
    private val queues = Seq.fill(idCount)(Module(new Queue(UInt(slaveCfg.wId.W), outstanding)))
    queues.zipWithIndex.foreach { case (queue, i) =>
      queue.io.enq.valid := push.valid && newId(push.bits) === i.U
      queue.io.enq.bits := push.bits
      queue.io.deq.ready := false.B
    }
    push.ready := VecInit(queues.map(_.io.enq.ready))(newId(push.bits))

    /** Original ID of the oldest request with this new ID; removed when `done`. */
    def restore(id: UInt, done: Bool): UInt = {
      queues.zipWithIndex.foreach { case (queue, i) => queue.io.deq.ready := done && id === i.U }
      VecInit(queues.map(_.io.deq.bits))(id)
    }
  }
  private val readIds = new IdQueues
  private val writeIds = new IdQueues

  // The ID is stored no later than the request leaves, so a response always finds it.
  private val ewireAr = e.EWire(m_axi.ar.bits.cloneType)
  private val ewireAw = e.EWire(m_axi.aw.bits.cloneType)
  new e.Fork(s_axi.ar, eager = false) {
    fork { val ar = Wire(m_axi.ar.bits.cloneType); ar := in; ar.id := newId(in.id); ar } :=> ewireAr
    fork { in.id } :=> readIds.push
  }
  new e.Fork(s_axi.aw, eager = false) {
    fork { val aw = Wire(m_axi.aw.bits.cloneType); aw := in; aw.id := newId(in.id); aw } :=> ewireAw
    fork { in.id } :=> writeIds.push
  }
  e.SourceBuffer(ewireAr, 2) :=> m_axi.ar
  e.SourceBuffer(ewireAw, 2) :=> m_axi.aw
  s_axi.w :=> m_axi.w

  new e.Transform(m_axi.r, s_axi.r) {
    out := in
    out.id := readIds.restore(in.id, m_axi.r.fire && in.last.asBool)
  }
  new e.Transform(m_axi.b, s_axi.b) {
    out := in
    out.id := writeIds.restore(in.id, m_axi.b.fire)
  }
}

object AxiInOrder {
  /** ID bits of the HBM mux ports (HasHBMInterconnect). */
  val idBits = 2
  val idCount: Int = 1 << idBits

  /** Merges masters into one. `idOf` groups them when there are more than idCount. */
  def merge(masters: Seq[axi4.full.Interface], idOf: Seq[Int], name: String): axi4.full.Interface = {
    val mux = Module(new axi4.full.components.Mux(
      axi4.full.components.MuxConfig(axiSlaveCfg = masters.head.cfg, numSlaves = masters.size))).suggestName(s"${name}Mux")
    masters.zip(mux.s_axi).foreach { case (master, slave) => master :=> bufferRequests(slave) }
    reduceIds(mux.m_axi, idOf, name)
  }

  /** Registers the requests into `slave`; data and responses pass through. */
  def bufferRequests(slave: axi4.full.Interface): axi4.full.Interface =
    axi4.full.MasterBuffer(slave, axi4.BufferConfig(ar = 2, aw = 2))

  def reduceIds(merged: axi4.full.Interface, idOf: Seq[Int], name: String): axi4.full.Interface =
    if (merged.cfg.wId <= idBits) merged
    else {
      val inOrder = Module(new AxiInOrder(merged.cfg, idOf)).suggestName(s"${name}InOrder")
      merged :=> inOrder.s_axi
      inOrder.m_axi
    }
}
