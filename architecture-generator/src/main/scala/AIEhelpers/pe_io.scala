package aiehelpers

import chisel3._

import chext.{elasticnew => e}
import e.ConnectOp._

import chext.amba.{axi4 => a4}
import a4.Ops._
import a4.full.{components => a4fc}
import chext.amba.axi4s
import axi4s.Casts._

import Descriptors._

case class PeRwPort(
    subPEName: String,
    index: Int,
    sourceTask: axi4s.Interface,
    sinkResult: Option[axi4s.Interface],
    internalSinkResult: Option[e.Interface[axi4s.FullChannel]],
    m_axi: a4.RawInterface
) {
  def instanceName: String = s"${subPEName}_${index}"
}

case class PeSharedHardCilkInput(
    taskName: String,
    index: Int,
    portName: String,
    logicalWidth: Int,
    sink: axi4s.Interface
)

case class PeSharedHardCilkOutput(
    taskName: String,
    index: Int,
    portName: String,
    logicalWidth: Int,
    source: axi4s.Interface
)

case class PeSharedPackedOutput(physicalPortName: String, source: axi4s.Interface)

case class PeSharedPacketInput(physicalPortName: String, sink: axi4s.Interface)

case class PeSharedPacketOutput(
    groupName: String,
    physicalPortName: String,
    source: axi4s.Interface
)

case class PeSplitPhysicalInput(
    group: StreamSplitterGroup,
    sink: axi4s.Interface
)

case class PeSplitDataOutput(
    route: StreamSplitterDataRoute,
    source: axi4s.Interface
)

class PeIO(
    subPEs: Map[String, SubPEDescriptor],
    count: Int,
    taskName: String = "",
    sharingGroups: Seq[AIEPlioPhysicalSharingGroupDescriptor] = Seq.empty,
    outputSplitterGroups: Seq[StreamSplitterGroup] = Seq.empty,
    directCreditRoutes: Seq[StreamSplitterDataRoute] = Seq.empty,
    lanesPerPE: Int = 1
) extends Module {
  // `count` and every index below are lanes: copies of the AIE pipeline. Each
  // group of lanesPerPE consecutive lanes belongs to one HardCilk PE.
  require(count >= 0, "count must be non-negative")
  require(lanesPerPE >= 1 && count % lanesPerPE == 0, "lanes must fill whole PEs")
  require(sharingGroups.forall(_.taskName == taskName),
    s"Every sharing group passed to PeIO($taskName) must belong to task '$taskName'")
  require(outputSplitterGroups.forall(_.taskName == taskName),
    s"Every output splitter passed to PeIO($taskName) must belong to task '$taskName'")

  private def isSharedReadResponse(subPEName: String, index: Int): Boolean =
    sharingGroups.exists { group =>
      group.sourceKind == AiePlioSourceKind.ReadResponse &&
      group.sourceSubPEName == subPEName &&
      group.peIndices.contains(index)
    }

  private val localCreditReturnPulses =
    scala.collection.mutable.Map[(String, Int), Bool]()

  /**
    * A HardCilk-input credit is an explicit record emitted by the AIE kernel
    * when it consumes that input. Used by memory-request and direct task
    * outputs alike; ordinary application records must not create credits.
    */
  private def connectRwRequestOutput(
      subPEName: String,
      index: Int,
      returnPort: String,
      source: axi4s.Interface,
      destination: axi4s.Interface
  ): Unit = {
    val creditGroups = sharingGroups.filter { group =>
      group.direction == "plToAie" &&
      group.subPEName == subPEName &&
      group.peIndices.contains(index) &&
      group.creditReturnPort == returnPort &&
      !outputSplitterGroups.exists(s => s.peIndex == index &&
        s.creditGroups.exists(_.name == group.name))
    }
    if (creditGroups.isEmpty) {
      source.asLite :=> destination.asLite
    } else {
      require(source.cfg.onlyRV && destination.cfg.onlyRV &&
        source.cfg.wData == destination.cfg.wData && source.cfg.wData >= 64,
        s"Explicit AIE credit return on $subPEName[$index].$returnPort requires a >=64-bit ready/valid stream")
      val pulses = V5CreditReturn(
        source.asLite, destination.asLite,
        creditGroups.map(_.creditTag), reset.asBool)
      creditGroups.zip(pulses).foreach { case (group, pulse) =>
        localCreditReturnPulses((group.name, index)) = pulse
      }
    }
  }

  private case class SplitterResult(
      physicalInput: PeSplitPhysicalInput,
      dataOutputs: Seq[PeSplitDataOutput],
      creditPulses: Seq[(AIEPlioPhysicalSharingGroupDescriptor, Int, Bool)]
  )

  private val internallySharedSplitters = sharingGroups.filter(_.sourceKind == AiePlioSourceKind.PackedOutput)
    .flatMap(g => g.peIndices.map(i => (g.taskName, i,
      normalizedEndpoint(g.subPEName), g.portName))).toSet

  private def normalizedEndpoint(name: String): String =
    if (subPEs.contains(name)) name.toLowerCase.replaceAll("[^a-z0-9_]", "") else name

  /** Tagged stream of a lane plan: the tag comes first and records are only as
    * long as their own payload.
    */
  private def taggedOutput(group: StreamSplitterGroup): SplitterResult = {
    val demux = Module(new Util.TaggedRecordDemux(Util.TaggedRecordDemuxConfig(
      group.dataRoutes.map(_.bitWidth), group.tagBeatBits, group.creditGroups.size)))
    demux.suggestName(s"${group.endpointName}_${group.peIndex}_taggedDemux")
    val input =
      if (internallySharedSplitters((group.taskName, group.peIndex, group.endpointName, group.aiePortType)))
        Wire(axi4s.Slave(demux.s_axis.cfg))
      else IO(axi4s.Slave(demux.s_axis.cfg)).suggestName(group.physicalPortName)
    input.asLite :=> demux.s_axis.asLite

    val dataOutputs = group.dataRoutes.zip(demux.m_axis).map { case (route, source) =>
      val output = IO(axi4s.Master(axi4s.Config(wData = route.bitWidth, onlyRV = true)))
        .suggestName(s"${group.endpointName}_${group.peIndex}_${route.portType}_split")
      source.asLite :=> output.asLite
      PeSplitDataOutput(route, output)
    }
    SplitterResult(PeSplitPhysicalInput(group, input), dataOutputs,
      group.creditGroups.zip(demux.credit).map { case (credit, pulse) => (credit, group.peIndex, pulse) })
  }

  private val outputSplitters = outputSplitterGroups.map { group => if (group.tagBeatBits > 0) taggedOutput(group) else {
    val cfg = StreamSplitter_Config(group.outputWidths, shouldBufferOutput = true,
      shouldBufferInput = !LutOpt.enabled("splitter_lean"))
    val dut = Module(new StreamSplitter_Basic(cfg))
    dut.suggestName(s"${group.endpointName}_${group.peIndex}_streamSplitter")
    val input =
      if (internallySharedSplitters((group.taskName, group.peIndex, group.endpointName, group.aiePortType)))
        Wire(axi4s.Slave(cfg.inputCfg))
      else IO(axi4s.Slave(cfg.inputCfg)).suggestName(group.physicalPortName)
    input.asLite :=> dut.input.asLite

    val dataOutputs = group.dataRoutes.zip(dut.outputs).map { case (route, source) =>
      val output = IO(axi4s.Master(axi4s.Config(
        wData = route.bitWidth, onlyRV = true)))
        .suggestName(s"${group.endpointName}_${group.peIndex}_${route.portType}_split")
      source.asLite :=> output.asLite
      PeSplitDataOutput(route, output)
    }
    val creditPulses = group.creditGroups.zip(
      dut.outputs.drop(group.dataRoutes.size)).map { case (creditGroup, source) =>
      source.asLite.ready := !reset.asBool
      (creditGroup, group.peIndex, source.asLite.fire)
    }
    SplitterResult(PeSplitPhysicalInput(group, input), dataOutputs, creditPulses)
  }}

  val splitPhysicalInputs: Seq[PeSplitPhysicalInput] =
    outputSplitters.map(_.physicalInput).filterNot { split =>
      internallySharedSplitters((split.group.taskName, split.group.peIndex,
        split.group.endpointName, split.group.aiePortType))
    }
  val splitDataOutputs: Seq[PeSplitDataOutput] =
    outputSplitters.flatMap(_.dataOutputs)
  private val creditReturns = outputSplitters.flatMap(_.creditPulses)

  private def isSharedRwRequest(subPEName: String, index: Int): Boolean =
    sharingGroups.exists(group => group.sourceKind == AiePlioSourceKind.RwRequest &&
      group.subPEName == subPEName && group.peIndices.contains(index))

  private def usesSharedEngine(req: RWRequestDescriptor): Boolean = req.shared && lanesPerPE > 1

  private val internalRwPorts: Seq[PeRwPort] =
    (0 until count).flatMap { index =>
      subPEs.toSeq.sortBy(_._1).flatMap { case (name, descriptor) =>
        descriptor.rwRequest.filterNot(usesSharedEngine).map { req =>
          val instanceName = s"${name}_${index}"
          println(s"Generating rwPort for PE ${descriptor.peName}, subPE $name, index $index, type ${req.`type`}, mode ${req.mode}")

          (req.`type`, req.mode) match {
            case ("read", "single") =>
              val cfg = ReadSingle_Config(dataWidth = req.portWidth)
              val dut = Module(new ReadSingle_Basic(cfg))

              val sourceTask =
                (if (isSharedRwRequest(name, index)) Wire(axi4s.Slave(cfg.inputCfg))
                 else IO(axi4s.Slave(cfg.inputCfg)).suggestName(s"${instanceName}_sourceTask"))
              val internalSinkResult =
                e.EWire(new axi4s.FullChannel(cfg.outputCfg))
              val sinkResult =
                if (isSharedReadResponse(name, index)) {
                  None
                } else {
                  val external = IO(axi4s.Master(cfg.outputCfg))
                    .suggestName(s"${instanceName}_sinkResult")
                  internalSinkResult :=> external.asFull
                  Some(external)
                }
              val m_axi =
                Wire(a4.Master(cfg.axiCfg)).suggestName(s"${instanceName}_m_axi")

              connectRwRequestOutput(
                name, index, s"readSingle${req.portWidth}Out",
                sourceTask, dut.sourceTask)
              dut.sinkResult.asFull :=> internalSinkResult
              dut.m_axi :=> m_axi.asFull

              PeRwPort(
                name,
                index,
                sourceTask,
                sinkResult,
                Some(internalSinkResult),
                m_axi
              )

            case ("read", "stream") =>
              val cfg = ReadStream_Config(dataWidth = req.portWidth)
              val dut = Module(new ReadStreamWSplitter_Basic(cfg))

              val sourceTask =
                (if (isSharedRwRequest(name, index)) Wire(axi4s.Slave(cfg.inputCfg))
                 else IO(axi4s.Slave(cfg.inputCfg)).suggestName(s"${instanceName}_sourceTask"))
              val internalSinkResult =
                e.EWire(new axi4s.FullChannel(cfg.outputCfg))
              val sinkResult =
                if (isSharedReadResponse(name, index)) {
                  None
                } else {
                  val external = IO(axi4s.Master(cfg.outputCfg))
                    .suggestName(s"${instanceName}_sinkResult")
                  internalSinkResult :=> external.asFull
                  Some(external)
                }
              val m_axi =
                Wire(a4.Master(cfg.axiCfg)).suggestName(s"${instanceName}_m_axi")

              connectRwRequestOutput(
                name, index, s"readStream${req.portWidth}Out",
                sourceTask, dut.sourceTask)
              dut.sinkResult.asFull :=> internalSinkResult
              dut.m_axi :=> m_axi.asFull

              PeRwPort(
                name,
                index,
                sourceTask,
                sinkResult,
                Some(internalSinkResult),
                m_axi
              )

            case ("write", "single") =>
              val cfg = WriteSingle_Config(dataWidth = req.portWidth)
              val dut = Module(new WriteSingle_Basic(cfg))

              val sourceTask =
                (if (isSharedRwRequest(name, index)) Wire(axi4s.Slave(cfg.inputCfg))
                 else IO(axi4s.Slave(cfg.inputCfg)).suggestName(s"${instanceName}_sourceTask"))
              val m_axi =
                Wire(a4.Master(cfg.axiCfg)).suggestName(s"${instanceName}_m_axi")

              connectRwRequestOutput(
                name, index, s"writeSingle${req.portWidth}Out",
                sourceTask, dut.sourceTask)
              dut.m_axi :=> m_axi.asFull

              PeRwPort(name, index, sourceTask,
                None, None, m_axi)

            case other =>
              throw new Exception(s"Unsupported rwRequest for subPE $name: $other")
          }
        }
      }
    }

  // rwRequest.shared: one engine serves all lanes of a PE. Each lane still has
  // its own request and result port; all lanes of the PE name the same master.
  private val sharedRwPorts: Seq[PeRwPort] =
    for {
      pe <- 0 until count / lanesPerPE
      (name, descriptor) <- subPEs.toSeq.sortBy(_._1)
      req <- descriptor.rwRequest.toSeq.filter(usesSharedEngine)
      port <- sharedEnginePorts(name, pe, req)
    } yield port

  private def sharedEnginePorts(name: String, pe: Int, req: RWRequestDescriptor): Seq[PeRwPort] = {
    val lanes = (pe * lanesPerPE until (pe + 1) * lanesPerPE)
    val portType = StreamSplitterPlan.rwPort(req)
    val engineName = s"${name}_pe$pe"

    def requestPort(lane: Int, cfg: axi4s.Config): axi4s.Interface =
      if (isSharedRwRequest(name, lane)) Wire(axi4s.Slave(cfg)).suggestName(s"${name}_${lane}_sourceTask")
      else IO(axi4s.Slave(cfg)).suggestName(s"${name}_${lane}_sourceTask")

    def readPorts(engineTask: axi4s.Interface, engineResult: axi4s.Interface, engineMaster: a4.RawInterface): Seq[PeRwPort] = {
      val m_axi = Wire(a4.Master(engineMaster.cfg)).suggestName(s"${engineName}_m_axi")
      engineMaster :=> m_axi.asFull
      val shared = Module(new SharedReadEngine(lanesPerPE, req.portWidth, req.mode == "stream"))
        .suggestName(s"${engineName}_sharedEngine")
      shared.engineTask.asLite :=> engineTask.asLite
      engineResult.asFull :=> shared.engineResult.asFull
      lanes.zipWithIndex.map { case (lane, i) =>
        val sourceTask = requestPort(lane, engineTask.cfg)
        connectRwRequestOutput(name, lane, portType, sourceTask, shared.sourceTask(i))
        val ewireResult = e.EWire(new axi4s.FullChannel(engineResult.cfg))
        shared.sinkResult(i).asFull :=> ewireResult
        val sinkResult = Option.when(!isSharedReadResponse(name, lane)) {
          val external = IO(axi4s.Master(engineResult.cfg)).suggestName(s"${name}_${lane}_sinkResult")
          ewireResult :=> external.asFull
          external
        }
        PeRwPort(name, lane, sourceTask, sinkResult, Some(ewireResult), m_axi)
      }
    }

    (req.`type`, req.mode) match {
      case ("read", "single") =>
        val dut = Module(new ReadSingle_Basic(ReadSingle_Config(dataWidth = req.portWidth)))
        readPorts(dut.sourceTask, dut.sinkResult, dut.m_axi)
      case ("read", "stream") =>
        val dut = Module(new ReadStreamWSplitter_Basic(ReadStream_Config(dataWidth = req.portWidth)))
        readPorts(dut.sourceTask, dut.sinkResult, dut.m_axi)
      case ("write", "single") =>
        // Writes have no response, so the lanes only take turns.
        val cfg = WriteSingle_Config(dataWidth = req.portWidth)
        val dut = Module(new WriteSingle_Basic(cfg))
        val m_axi = Wire(a4.Master(cfg.axiCfg)).suggestName(s"${engineName}_m_axi")
        dut.m_axi :=> m_axi.asFull
        val requests = lanes.map { lane =>
          val sourceTask = requestPort(lane, cfg.inputCfg)
          val ewireRequest = e.EWire(chiselTypeOf(dut.sourceTask.asLite.bits))
          val lite = Wire(axi4s.Master(cfg.inputCfg))
          connectRwRequestOutput(name, lane, portType, sourceTask, lite)
          lite.asLite :=> ewireRequest
          (PeRwPort(name, lane, sourceTask, None, None, m_axi), ewireRequest)
        }
        val ewireNext = e.EWire(chiselTypeOf(dut.sourceTask.asLite.bits))
        e.Arbiter(requests.map(_._2), ewireNext, e.Chooser.rr)
        ewireNext :=> dut.sourceTask.asLite
        requests.map(_._1)
      case other =>
        throw new Exception(s"Unsupported shared rwRequest for subPE $name: $other")
    }
  }

  /** Lanes spread over the available IDs; so do engines that serve all lanes. */
  private def idGroups(ports: Seq[PeRwPort]): Seq[Int] = ports.zipWithIndex.map { case (port, i) =>
    (if (usesSharedEngine(subPEs(port.subPEName).rwRequest.get)) i else port.index) % AxiInOrder.idCount
  }

  // Share memory access within each PE, while retaining every task/result port.
  private val groupedMasters = (internalRwPorts ++ sharedRwPorts.groupBy(p => (p.index / lanesPerPE, p.subPEName))
      .toSeq.sortBy(_._1).map(_._2.minBy(_.index)))
    .groupBy(port => (port.index / lanesPerPE, subPEs(port.subPEName).peName))
    .toSeq.sortBy(_._1)
    .map { case (key @ (index, peName), ports) =>
      val groupName = s"${peName}_${index}"
      val slaveCfg = ports.head.m_axi.cfg.copy(
        wData = ports.map(_.m_axi.cfg.wData).max
      )
      val muxCfg = a4fc.MuxConfig(axiSlaveCfg = slaveCfg, numSlaves = ports.size)
      // Merged lanes share the few IDs that the HBM side takes, see AxiInOrder.
      val reducesIds = lanesPerPE > 1 && muxCfg.axiMasterCfg.wId > AxiInOrder.idBits
      val masterCfg = if (reducesIds) muxCfg.axiMasterCfg.copy(wId = AxiInOrder.idBits) else muxCfg.axiMasterCfg
      val m_axi = IO(a4.Master(masterCfg)).suggestName(s"${groupName}_m_axi")

      if (ports.size == 1) {
        ports.head.m_axi :=> m_axi.asFull
      } else {
        val memoryMux = Module(new a4fc.Mux(muxCfg)).suggestName(s"${groupName}_memoryMux")
        // With lanes the arbiters get wide: cut the path from one engine through them to another.
        val muxInputs = if (lanesPerPE > 1) memoryMux.s_axi.map(AxiInOrder.bufferRequests) else memoryMux.s_axi
        ports.zip(muxInputs).foreach { case (port, slave) =>
          if (port.m_axi.cfg == slaveCfg) {
            port.m_axi :=> slave
          } else {
            val widthConverter = Module(new a4fc.ProtocolConverter(
              a4fc.ProtocolConverterConfig(
                axiSlaveCfg = port.m_axi.cfg,
                axiMasterCfg = slaveCfg
              )
            )).suggestName(s"${port.instanceName}_widthConverter")
            port.m_axi :=> widthConverter.s_axi
            widthConverter.m_axi :=> slave
          }
        }
        val merged =
          if (reducesIds) AxiInOrder.reduceIds(memoryMux.m_axi, idGroups(ports), groupName)
          else memoryMux.m_axi
        merged :=> m_axi.asFull
      }
      key -> m_axi
    }

  private val masterByPE = groupedMasters.toMap

  // Entries in the same PE replica refer to the same exposed AXI master.
  val rwPorts: Seq[PeRwPort] = (internalRwPorts ++ sharedRwPorts).map { port =>
    port.copy(m_axi = masterByPE((port.index / lanesPerPE, subPEs(port.subPEName).peName)))
  }

  val axiMasters: Seq[a4.full.Interface] =
    groupedMasters.map(_._2.asFull)
  // Direct task outputs bypass StreamSplitter and memory-request helpers.
  // Decode their credit records before connecting the packetizer credit sinks.
  val directCreditOutputs = directCreditRoutes.map { route =>
    val cfg = axi4s.Config(wData = route.bitWidth, onlyRV = true)
    val input = IO(axi4s.Slave(cfg))
      .suggestName(s"directCredit_${route.peIndex}_${route.portType}_in")
    val output = IO(axi4s.Master(cfg))
      .suggestName(s"directCredit_${route.peIndex}_${route.portType}_out")
    connectRwRequestOutput(route.endpointName, route.peIndex, route.portType, input, output)
    (route, input, output)
  }

  private case class PacketizerResult(
      hardCilkInputs: Seq[PeSharedHardCilkInput],
      packetOutput: PeSharedPacketOutput,
      readResponseKeys: Set[(String, Int)]
  )

  private def connectCreditReturns(
      group: AIEPlioPhysicalSharingGroupDescriptor,
      sinks: Seq[Bool]
  ): Unit = {
    require(sinks.length == group.fanIn,
      s"AIE PLIO sharing group '${group.name}' has the wrong number of credit sinks")

    group.peIndices.zipWithIndex.foreach { case (peIndex, laneIndex) =>
      // Uniform slot credits: only receiver consumption replenishes a slot.
      {
        val splitPulse = creditReturns.collectFirst {
          case (creditGroup, creditPe, fire)
              if creditGroup.name == group.name && creditPe == peIndex => fire
        }
        val explicitPulse = localCreditReturnPulses.get((group.name, peIndex))
        val pulse = splitPulse.orElse(explicitPulse).getOrElse(throw new IllegalArgumentException(
          s"No credit-return input exists for ${group.name} lane $laneIndex"))
        sinks(laneIndex) := pulse
      }
    }
  }
  private def connectPacketMux(
      group: AIEPlioPhysicalSharingGroupDescriptor,
      inputCfg: axi4s.Config,
      packetCfg: axi4s.Config,
      packetInputs: Seq[axi4s.Interface],
      packetOutputSource: axi4s.Interface,
      streamMode: Boolean
  ): PacketizerResult = {
    val hardCilkInputs = scala.collection.mutable.ArrayBuffer[PeSharedHardCilkInput]()
    val readResponseKeys = scala.collection.mutable.Set[(String, Int)]()

    // An input that may use several lanes is named after the first of them.
    group.peIndices.grouped(group.lanesPerInput).map(_.head).zipWithIndex.foreach { case (peIndex, laneIndex) =>
      group.sourceKind match {
        case AiePlioSourceKind.HardCilkInput =>
          require(!streamMode,
            s"AIE PLIO sharing group '${group.name}': HardCilk inputs require single mode")
          val input = IO(axi4s.Slave(inputCfg))
            .suggestName(s"${group.name}_${group.portName}_${peIndex}")
          input.asLite :=> packetInputs(laneIndex).asLite
          hardCilkInputs += PeSharedHardCilkInput(
            taskName,
            peIndex,
            group.portName,
            group.logicalWidth,
            input
          )

        case AiePlioSourceKind.ReadResponse =>
          val key = (group.sourceSubPEName, peIndex)
          val response = rwPorts
            .find(port => port.subPEName == key._1 && port.index == key._2)
            .flatMap(_.internalSinkResult)
            .getOrElse(throw new IllegalArgumentException(
              s"AIE PLIO sharing group '${group.name}' cannot find read response ${key._1}[${key._2}]"
            ))

          if (streamMode) {
            response :=> packetInputs(laneIndex).asFull
          } else {
            new e.Transform(response, packetInputs(laneIndex).asLite) {
              out := in.data
            }
          }
          readResponseKeys += key

        case other =>
          throw new IllegalArgumentException(
            s"AIE PLIO sharing group '${group.name}' has unsupported source kind '$other'"
          )
      }
    }

    // Several groups on one PLIO are merged below (packetMerges).
    val output =
      if (group.plioFanIn == group.fanIn) IO(axi4s.Master(packetCfg)).suggestName(group.effectivePhysicalPortName)
      else Wire(axi4s.Master(packetCfg)).suggestName(s"${group.name}_packets")
    packetOutputSource.asFull :=> output.asFull

    PacketizerResult(
      hardCilkInputs.toSeq,
      PeSharedPacketOutput(group.name, group.effectivePhysicalPortName, output),
      readResponseKeys.toSet
    )
  }

  private val packetizers = sharingGroups.filter(_.direction == "plToAie").map { group =>
    // The AIE receive FIFO is the storage protected by these counters. One
    // credit reserves one complete fixed record or bounded stream segment.
    // Branches may have different depths to keep their receive FIFOs exclusive.
    val effectiveCreditCapacities = group.receiveCreditCapacities
    val effectiveInitialCredits = effectiveCreditCapacities

    group.mode match {
      case AiePlioSharingMode.Single if group.compact =>
        val dut = Module(new AiePacketMuxAnyLane(
          group.packetIds, group.lanesPerInput, group.logicalWidth, group.creditCapacity))
        dut.suggestName(s"${group.name}_packetMux")
        connectCreditReturns(group, dut.creditReturn.toSeq)
        connectPacketMux(group, dut.packetIn.head.cfg, dut.packetOut.cfg, dut.packetIn.toSeq, dut.packetOut, streamMode = false)

      case AiePlioSharingMode.Single =>
        val cfg = AiePacketMuxSingle_Config(
          packetIds = group.packetIds,
          dataWidth = group.logicalWidth,
          fifoDepth = group.fifoDepth,
          creditCapacities = effectiveCreditCapacities,
          initialCredits = effectiveInitialCredits,
          coalesceCreditsAtCapacity = false
        )
        val dut = Module(new AiePacketMuxSingleCredit_Basic(cfg))
        dut.suggestName(s"${group.name}_singlePacketMuxCredit")
        connectCreditReturns(group, dut.creditReturn.toSeq)
        connectPacketMux(
          group,
          cfg.inputCfg,
          cfg.outputCfg,
          dut.packetIn.toSeq,
          dut.packetOut,
          streamMode = false
        )

      case AiePlioSharingMode.Stream =>
        val cfg = AiePacketMuxStream_Config(
          packetIds = group.packetIds,
          dataWidth = group.logicalWidth,
          fifoDepth = group.fifoDepth,
          outputWidth = group.physicalPlioWidth,
          segmentBeats = group.segmentBeats,
          creditCapacities = effectiveCreditCapacities,
          initialCredits = effectiveInitialCredits,
          creditPerSegment = true
        )
        val dut = Module(new AiePacketMuxStreamCredit_Basic(cfg))
        dut.suggestName(s"${group.name}_streamPacketMuxCredit")
        connectCreditReturns(group, dut.creditReturn.toSeq)
        connectPacketMux(
          group,
          cfg.inputCfg,
          cfg.outputCfg,
          dut.packetIn.toSeq,
          dut.packetOut,
          streamMode = true
        )

      case other =>
        throw new IllegalArgumentException(
          s"AIE PLIO sharing group ${group.name} requested unknown mode $other"
        )
    }
  }

  val sharedHardCilkInputs: Seq[PeSharedHardCilkInput] =
    packetizers.flatMap(_.hardCilkInputs)

  val sharedReadResponseKeys: Set[(String, Int)] =
    packetizers.flatMap(_.readResponseKeys).toSet

  /** Groups that share a PLIO, with the PLIO name, in branch order. */
  private def multiPortPlios(direction: String): Seq[(String, Seq[AIEPlioPhysicalSharingGroupDescriptor])] =
    sharingGroups.filter(g => g.direction == direction && g.plioFanIn != g.fanIn)
      .groupBy(_.effectivePhysicalPortName).toSeq.sortBy(_._1)
      .map { case (plio, groups) => plio -> groups.sortBy(_.branchOffset) }

  private val packetMerges = multiPortPlios("plToAie").map { case (plio, groups) =>
    val merge = Module(new AiePacketMerge(groups.size)).suggestName(s"${plio}_packetMerge")
    groups.zip(merge.sources).foreach { case (group, source) =>
      packetizers.map(_.packetOutput).find(_.groupName == group.name).get.source.asFull :=> source.asFull
    }
    val output = IO(axi4s.Master(merge.sink.cfg)).suggestName(plio)
    merge.sink.asFull :=> output.asFull
    PeSharedPacketOutput(plio, plio, output)
  }

  val sharedPacketOutputs: Seq[PeSharedPacketOutput] =
    packetizers.map(_.packetOutput).filterNot(o => packetMerges.exists(_.physicalPortName == o.physicalPortName)) ++ packetMerges

  // Tagged streams on shared PLIOs. Packet length varies with the tag, so the
  // router only separates lanes; each lane's TaggedRecordDemux reads the records.
  private val packetRouters = sharingGroups
    .filter(g => g.direction == "aieToPl" && g.compact && g.sourceKind == AiePlioSourceKind.PackedOutput)
    .groupBy(_.effectivePhysicalPortName).toSeq.sortBy(_._1).map { case (plio, unordered) =>
      val groups = unordered.sortBy(_.branchOffset)
      val router = Module(new AiePacketRouter(groups.flatMap(_.packetIds))).suggestName(s"${plio}_packetRouter")
      val physical = IO(axi4s.Slave(router.packetIn.cfg)).suggestName(plio)
      physical.asFull :=> router.packetIn.asFull
      val streams = groups.flatMap(group => group.peIndices.map(lane => (group, lane)))
      streams.zip(router.wordsOut).foreach { case ((group, lane), words) =>
        val tagged = outputSplitters.map(_.physicalInput).find(input =>
          input.group.peIndex == lane && input.group.aiePortType == group.portName &&
            input.group.endpointName == normalizedEndpoint(group.subPEName)).get
        words.asLite :=> tagged.sink.asLite
      }
      PeSharedPacketInput(plio, physical)
    }

  private val outputDemuxes = sharingGroups.filter(g => g.direction == "aieToPl" &&
      !(g.compact && g.sourceKind == AiePlioSourceKind.PackedOutput)).map { group =>
    val cfg = AiePacketDemuxSingle_Config(group.packetIds, group.logicalWidth, group.fifoDepth)
    val dut = Module(new AiePacketDemuxSingle_Basic(cfg))
    dut.suggestName(s"${group.name}_singlePacketDemux")
    val physical = IO(axi4s.Slave(cfg.inputCfg)).suggestName(group.effectivePhysicalPortName)
    physical.asFull :=> dut.packetIn.asFull
    val packed = scala.collection.mutable.ArrayBuffer[PeSharedPackedOutput]()
    val logical = group.peIndices.zipWithIndex.flatMap { case (peIndex, lane) =>
      group.sourceKind match {
        case AiePlioSourceKind.HardCilkOutput =>
          val source = IO(axi4s.Master(cfg.outputCfg))
            .suggestName(s"${group.name}_${group.portName}_${peIndex}")
          dut.packetOut(lane).asLite :=> source.asLite
          Some(PeSharedHardCilkOutput(taskName, peIndex, group.portName,
            group.logicalWidth, source))
        case AiePlioSourceKind.PackedOutput =>
          outputSplitters.find(split => split.physicalInput.group.taskName == taskName &&
            split.physicalInput.group.peIndex == peIndex &&
            split.physicalInput.group.endpointName == group.subPEName.toLowerCase.replaceAll("[^a-z0-9_]", "") &&
            split.physicalInput.group.aiePortType == group.portName) match {
            case Some(split) =>
              require(split.physicalInput.sink.cfg.wData == group.logicalWidth,
                s"Output group ${group.name} width does not match tagged splitter input")
              dut.packetOut(lane).asLite :=> split.physicalInput.sink.asLite
            case None =>
              val name = s"${group.name}_packed_$peIndex"
              val source = IO(axi4s.Master(cfg.outputCfg)).suggestName(name)
              dut.packetOut(lane).asLite :=> source.asLite
              packed += PeSharedPackedOutput(name, source)
          }
          None
        case AiePlioSourceKind.RwRequest =>
          val request = rwPorts.find(p => p.subPEName == group.subPEName && p.index == peIndex)
            .getOrElse(throw new IllegalArgumentException(
              s"AIE PLIO group '${group.name}' has no read/write helper for PE $peIndex"))
          dut.packetOut(lane).asLite :=> request.sourceTask.asLite
          None
        case other =>
          throw new IllegalArgumentException(
            s"AIE PLIO group '${group.name}' has unsupported output source kind '$other'")
      }
    }
    (PeSharedPacketInput(group.effectivePhysicalPortName, physical), logical, packed.toSeq)
  }

  val sharedPacketInputs: Seq[PeSharedPacketInput] = outputDemuxes.map(_._1) ++ packetRouters
  val sharedHardCilkOutputs: Seq[PeSharedHardCilkOutput] = outputDemuxes.flatMap(_._2)
  val sharedPackedOutputs: Seq[PeSharedPackedOutput] = outputDemuxes.flatMap(_._3)
  val sharedRwRequestKeys: Set[(String, Int)] = sharingGroups
    .filter(_.sourceKind == AiePlioSourceKind.RwRequest)
    .flatMap(group => group.peIndices.map(index => (group.subPEName, index))).toSet
}
