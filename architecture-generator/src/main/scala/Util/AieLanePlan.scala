package Util

import Descriptors._
import aiehelpers.{StreamSplitterDataRoute, StreamSplitterGroup, StreamSplitterPlan}

object AieLanePlan {
  /** Streams per input PLIO that aiecompiler 2022.2 routed in every trial. An AIE
    * switch port matches packets with four slots, which wider splits can exhaust.
    */
  val reliableSplit = 4

  /** A PL-to-AIE input of a kernel. `producer` is the reading sub-PE of a read response. */
  case class InPort(name: String, width: Int, kind: String, producer: String = "", streamMode: Boolean = false)

  /** A logical AIE-to-PL output of a kernel. */
  case class OutPort(name: String, width: Int, isRw: Boolean)

  /** One kernel output port. More than one logical output means tagged records. */
  case class OutStream(ports: Vector[OutPort]) {
    val name: String = ports.map(_.name).mkString("_")
  }

  /** One AIE kernel of a task: a sub-PE, or the task itself when it has none. */
  case class Endpoint(
      task: String,
      key: String,
      inputs: Vector[InPort],
      outputs: Vector[OutStream],
      hasPredecessor: Boolean,
      hasSuccessor: Boolean
  )

  private case class SharedPlio(entry: PlioSharingDescriptor, task: String, ins: Vector[(Endpoint, InPort)],
      outs: Vector[(Endpoint, OutStream)]) {
    val branches: Int = entry.lanes * (ins.size + outs.size)
    def shared: Boolean = branches > 1
  }
}

/** Decides how the AIE lanes of a system reach the PL.
  *
  * Input: `duplicate`, `plioSharing` and `mergedOutputs`. Output: packet groups,
  * tagged streams and credit tags, used alike by RTL, AIE graph, connectivity and
  * kernel headers. `view` is a lane view (FullSysGenDescriptor.laneView): its PE
  * indices are lanes.
  */
class AieLanePlan(view: FullSysGenDescriptor) {
  import AieLanePlan._

  val endpoints: Vector[Endpoint] =
    view.taskDescriptors.filter(_.peHDLPath.isEmpty).toVector.flatMap(endpointsOf)

  private val plios: Vector[SharedPlio] = {
    val explicit = view.plioSharing.toVector.map(resolve)
    val covered = explicit.flatMap(p => p.ins.map { case (e, i) => (e.key, i.name) } ++ p.outs.map { case (e, o) => (e.key, o.name) })
    require(covered.distinct.size == covered.size,
      s"plioSharing lists a stream more than once: ${covered.diff(covered.distinct).distinct.map { case (e, p) => s"$e.$p" }.mkString(", ")}")

    // Lanes of one PE share their PLIOs unless plioSharing says otherwise.
    val default = endpoints.filter(e => view.lanesPerPE(e.task) > 1).flatMap { e =>
      val lanes = view.lanesPerPE(e.task)
      e.inputs.filterNot(i => covered.contains((e.key, i.name))).map(i =>
        SharedPlio(PlioSharingDescriptor(List(s"${e.key}.${i.name}"), lanes), e.task, Vector((e, i)), Vector.empty)) ++
      e.outputs.filterNot(o => covered.contains((e.key, o.name))).map(o =>
        SharedPlio(PlioSharingDescriptor(List(s"${e.key}.${o.name}"), lanes), e.task, Vector.empty, Vector((e, o))))
    }
    explicit ++ default
  }
  plios.foreach(checkLanes)
  plios.filter(p => p.ins.nonEmpty && p.branches > AieLanePlan.reliableSplit).foreach(p => println(
    s"[AieLanePlan] Warning: plioSharing '${p.entry.label}' splits one PLIO into ${p.branches} AIE streams. " +
      s"aiecompiler 2022.2 often fails to route more than ${AieLanePlan.reliableSplit} (error 77-4394); use fewer lanes if it does."))

  private val inputGroups: List[AIEPlioPhysicalSharingGroupDescriptor] =
    plios.filter(p => p.shared && p.ins.nonEmpty).flatMap(buildInputGroups).toList

  private val multiPortOutputs: Set[(String, String)] =
    plios.filter(_.outs.size > 1).flatMap(_.outs.map { case (e, o) => (e.key, o.name) }).toSet

  /** Inputs whose credits return on this stream, in tag order. */
  private def creditsOf(e: Endpoint, stream: OutStream, lane: Int): Vector[AIEPlioPhysicalSharingGroupDescriptor] =
    inputGroups.filter(g => g.subPEName == e.key && g.peIndices.contains(lane) &&
      stream.ports.exists(_.name == g.creditReturnPort)).sortBy(_.portName).toVector

  /** A tagged record starts with one beat holding the index of its logical output,
    * or of a credit. Streams with one meaning per record have no tag.
    */
  def isTagged(e: Endpoint, stream: OutStream): Boolean =
    stream.ports.size > 1 || creditsOf(e, stream, 0).nonEmpty || multiPortOutputs((e.key, stream.name))

  /** All packet groups. Inputs come first; the order fixes nothing outside this plan. */
  val groups: List[AIEPlioPhysicalSharingGroupDescriptor] =
    inputGroups ++ plios.filter(p => p.shared && p.outs.nonEmpty).flatMap(buildOutputGroups)

  def isShared(e: Endpoint, portName: String): Boolean =
    groups.exists(g => g.subPEName == e.key && g.portName == portName)

  /** Elements per packet of a shared burst input. */
  def segmentBeats(e: Endpoint, portName: String): Int =
    inputGroups.find(g => g.subPEName == e.key && g.portName == portName).get.segmentBeats

  /** Words in a tag: one beat of the stream's PLIO. */
  def tagWords(e: Endpoint, stream: OutStream): Int = if (isShared(e, stream.name)) 1 else MergedOutputs.beatBits / 32

  /** Input port name -> tag of its credit record on the stream. */
  def creditTags(e: Endpoint, stream: OutStream): Vector[(String, Int)] =
    creditsOf(e, stream, 0).zipWithIndex.map { case (g, i) => (g.portName, stream.ports.size + i) }

  val taggedStreams: Vector[StreamSplitterGroup] =
    for {
      e <- endpoints
      stream <- e.outputs if isTagged(e, stream)
      lane <- (0 until laneCount(e.task)).toVector
    } yield StreamSplitterGroup(
      taskName = e.task, peIndex = lane, endpointName = view.aieEndpointName(e.key), aiePortType = stream.name,
      dataRoutes = stream.ports.map(p => StreamSplitterDataRoute(e.task, lane, view.aieEndpointName(e.key), p.name, p.width)),
      creditGroups = creditsOf(e, stream, lane),
      tagBeatBits = 32 * tagWords(e, stream))

  /** Lanes that take records of a PE input from one mux; 1 when every lane has its own stream. */
  def lanesPerInput(task: String, port: String): Int =
    groups.find(g => g.taskName == task && g.portName == port && g.sourceKind == AiePlioSourceKind.HardCilkInput)
      .map(_.lanesPerInput).getOrElse(1)

  // --- construction helpers ---

  private def laneCount(task: String): Int = view.taskDescriptors.find(_.name == task).get.numProcessingElements

  private def endpointsOf(task: TaskDescriptor): Vector[Endpoint] = {
    val connections = view.getSystemConnectionsDescriptor().connections
    def unique(ports: Seq[(String, Int)]): Vector[(String, Int)] = {
      require(ports.map(_._1).distinct.size == ports.size,
        s"Task '${task.name}': a lane port connects to several HardCilk ports (${ports.map(_._1).mkString(",")})")
      ports.toVector
    }
    val hardInputs = unique(connections.collect {
      case c if c.dstPort.parentType == "PE" && c.dstPort.parentName == task.name && c.dstPort.parentIndex == 0 =>
        (c.dstPort.bindPortType, c.bitWidth)
    })
    val hardOutputs = unique(connections.collect {
      case c if c.srcPort.parentType == "PE" && c.srcPort.parentName == task.name && c.srcPort.parentIndex == 0 =>
        (c.srcPort.bindPortType, c.bitWidth)
    } ++ Option.when(task.generateArgOutWriteBuffer)(("argDataOut", view.argDataOutBundleWidth(task)))
      ++ Option.when(task.generateSpawnNextWriteBuffer)(("spawnNext", view.spawnNextBundleWidth(task))))

    require(!task.generateArgOutWriteBuffer || task.argumentSizeList.distinct.size == 1,
      s"Task '${task.name}': argDataOut records need one argument size, not ${task.argumentSizeList.distinct.mkString(", ")}")

    val names = StreamSplitterPlan.chain(view, task.name)
    val keys = if (names.isEmpty) Vector(task.name) else names
    def sub(key: String): SubPEDescriptor = view.subPEList.getOrElse(key, SubPEDescriptor(task.name))
    def inputOwner(port: String) = keys.find(k => sub(k).taskInputPorts.contains(port)).getOrElse(keys.head)
    def outputOwner(port: String) = keys.find(k => sub(k).taskOutputPorts.contains(port)).getOrElse(keys.last)
    val merged = view.mergedOutputsOf(task.name)

    keys.map { key =>
      val responses = keys.flatMap(k => sub(k).rwRequest.filter(r => r.`type` == "read" && r.nextsubPE.contains(key)).map(k -> _))
      val inputs = hardInputs.filter { case (port, _) => inputOwner(port) == key }
        .map { case (port, width) => InPort(port, width, AiePlioSourceKind.HardCilkInput) } ++
        responses.map { case (producer, r) =>
          InPort(s"read${r.mode.capitalize}${r.portWidth}In", r.portWidth, AiePlioSourceKind.ReadResponse, producer, r.mode == "stream")
        }

      val ports = hardOutputs.filter { case (port, _) => outputOwner(port) == key }.map { case (port, width) => OutPort(port, width, isRw = false) } ++
        sub(key).rwRequest.map(r => OutPort(StreamSplitterPlan.rwPort(r), StreamSplitterPlan.sourceWidth(r), isRw = true))
      val streams = merged.toVector.flatMap { group =>
        val members = group.flatMap(m => ports.find(_.name == m)).toVector
        require(members.isEmpty || members.size == group.size,
          s"Task '${task.name}': mergedOutputs group (${group.mkString(",")}) spans several sub-PEs; '$key' has only ${members.map(_.name).mkString(",")}")
        Option.when(members.nonEmpty)(OutStream(members))
      }
      val mergedNames = streams.flatMap(_.ports.map(_.name)).toSet
      val outputs = streams ++ ports.filterNot(p => mergedNames(p.name)).map(p => OutStream(Vector(p)))

      val hasPredecessor = responses.nonEmpty
      val hasSuccessor = sub(key).rwRequest.exists(_.nextsubPE.nonEmpty)
      def kernel = s"AIE kernel '$key'"
      require(inputs.size + (if (hasPredecessor) 1 else 0) <= 2,
        s"$kernel has more than two input streams: ${inputs.map(_.name).mkString(", ")}")
      require(outputs.size + (if (hasSuccessor) 1 else 0) <= 2,
        s"$kernel has more than two output streams: ${outputs.map(_.name).mkString(", ")}. Combine some with the task's mergedOutputs")
      Endpoint(task.name, key, inputs, outputs, hasPredecessor, hasSuccessor)
    }
  }

  private def resolve(entry: PlioSharingDescriptor): SharedPlio = {
    entry.validate()
    val found = entry.ports.map { spec =>
      val Array(key, port) = spec.split('.')
      val e = endpoints.find(_.key == key).getOrElse(throw new IllegalArgumentException(
        s"requirement failed: plioSharing '${entry.label}': no AIE kernel '$key'. Available: ${endpoints.map(_.key).mkString(", ")}"))
      val in = e.inputs.find(_.name == port).map(e -> _)
      val out = e.outputs.find(s => s.name == port || s.ports.exists(_.name == port)).map(e -> _)
      require(in.nonEmpty || out.nonEmpty,
        s"plioSharing '${entry.label}': '$key' has no PL port '$port'. Available: ${(e.inputs.map(_.name) ++ e.outputs.map(_.name)).mkString(", ")}")
      (in, out)
    }
    val ins = found.flatMap(_._1).distinct.toVector
    val outs = found.flatMap(_._2).distinct.toVector
    require(ins.isEmpty || outs.isEmpty, s"plioSharing '${entry.label}': inputs and outputs cannot share a PLIO")
    val tasks = (ins.map(_._1.task) ++ outs.map(_._1.task)).distinct
    require(tasks.size == 1, s"plioSharing '${entry.label}': all ports must belong to one task")
    // Records of a later kernel (for example credits) may be what drains an
    // earlier kernel's memory requests, so they must not queue behind them.
    require(outs.map(_._1.key).distinct.size <= 1,
      s"plioSharing '${entry.label}': outputs of different kernels cannot share a PLIO")
    SharedPlio(entry, tasks.head, ins, outs)
  }

  private def checkLanes(p: SharedPlio): Unit = {
    val lanes = p.entry.lanes
    val duplicate = view.lanesPerPE(p.task)
    val total = laneCount(p.task)
    require(total % lanes == 0,
      s"plioSharing '${p.entry.label}': lanes ($lanes) must divide the ${total} lanes of task '${p.task}' (PEs x duplicate)")
    require(lanes % duplicate == 0 || duplicate % lanes == 0,
      s"plioSharing '${p.entry.label}': lanes ($lanes) and duplicate ($duplicate) must divide each other")
    require(p.branches <= 32,
      s"plioSharing '${p.entry.label}': ${p.branches} streams on one PLIO; packet IDs allow 32")
  }

  private def plioName(p: SharedPlio, chunk: Int): String = {
    val first = p.ins.headOption.map(_._1).getOrElse(p.outs.head._1)
    val ports = p.ins.map(_._2.name) ++ p.outs.map(_._2.name)
    s"${view.aieEndpointName(first.key)}_${ports.mkString("_")}_s$chunk"
  }

  private def group(p: SharedPlio, e: Endpoint, portName: String, index: Int, chunk: Int, direction: String,
      logicalWidth: Int, sourceKind: String): AIEPlioPhysicalSharingGroupDescriptor = {
    val lanes = p.entry.lanes
    val total = laneCount(p.task)
    val peIndices = (chunk * lanes until (chunk + 1) * lanes).toList
    val endpointName = view.aieEndpointName(e.key)
    AIEPlioPhysicalSharingGroupDescriptor(
      name = s"${endpointName}_${portName}_g$chunk",
      direction = direction, mode = AiePlioSharingMode.Single, taskName = p.task, subPEName = e.key, portName = portName,
      peIndices = peIndices,
      members = peIndices.map(i => s"$endpointName${if (total > 1) s"_$i" else ""}_$portName"),
      physicalPortName = plioName(p, chunk),
      physicalPlioWidth = 32, fifoDepth = 2, logicalWidth = logicalWidth,
      sourceKind = sourceKind, sourceSubPEName = "",
      creditCapacity = 1, initialCredits = 1, creditReturnPort = "", creditTiming = AiePlioCreditTiming.AfterConsume,
      aieFifoDepth = 0, segmentBeats = 0, lengthDriven = false, creditTag = 0,
      compact = true, branchOffset = index * lanes, plioBranches = p.branches)
  }

  private def buildInputGroups(p: SharedPlio): Vector[AIEPlioPhysicalSharingGroupDescriptor] = {
    val groups =
      for {
        chunk <- (0 until laneCount(p.task) / p.entry.lanes).toVector
        ((e, port), index) <- p.ins.zipWithIndex
      } yield buildInputGroup(p, e, port, index, chunk)
    groups.groupBy(_.effectivePhysicalPortName).toVector.sortBy(_._1).flatMap(x => separateFifoDepths(p, x._2))
  }

  /** Branches of a packet split need distinct FIFO depths, all below 40 words. The
    * lanes of one port use consecutive depths; the ports of a PLIO follow each other.
    */
  private def separateFifoDepths(
      p: SharedPlio, groups: Vector[AIEPlioPhysicalSharingGroupDescriptor]
  ): Vector[AIEPlioPhysicalSharingGroupDescriptor] = {
    var next = 0
    val placed = groups.sortBy(g => (g.aieFifoDepth, g.branchOffset)).map { g =>
      val depth = math.max(next, g.aieFifoDepth)
      next = depth + g.fanIn
      g.copy(aieFifoDepth = depth)
    }
    require(next <= 40,
      s"plioSharing '${p.entry.label}': the receive FIFOs of ${p.branches} streams on one PLIO need depths up to ${next - 1} words; the limit is 39. Use fewer lanes")
    placed.sortBy(_.branchOffset)
  }

  private def buildInputGroup(p: SharedPlio, e: Endpoint, port: InPort, index: Int, chunk: Int): AIEPlioPhysicalSharingGroupDescriptor = {
      val label = s"plioSharing '${p.entry.label}'"
      require(port.width % 32 == 0, s"$label: '${port.name}' is ${port.width} bits wide; packets carry 32-bit words")
      require(!port.streamMode || p.entry.lanes >= 2, s"$label: stream input '${port.name}' needs lanes >= 2")
      val isHardCilk = port.kind == AiePlioSourceKind.HardCilkInput

      // A receive unit is what one credit admits: a record, or a stream packet.
      val segmentBeats = if (!port.streamMode) 0 else if (p.entry.segmentBeats > 0) p.entry.segmentBeats else math.max(1, 256 / port.width)
      val unit = port.width / 32 * math.max(1, segmentBeats)
      // Deeper than one unit only as far as the other branches leave room.
      val limit = 40 - p.branches
      val wantedUnits = if (isHardCilk) 1 else if (port.streamMode) 2 else 4
      val fifo = if (p.entry.fifoWords > 0) p.entry.fifoWords else math.max(unit, math.min(limit, math.max(4, unit * wantedUnits)))
      require(fifo >= unit, s"$label: fifoWords ($fifo) must hold a whole receive unit of '${port.name}', $unit words")
      // By default a lane holds one task, so tasks do not wait behind a busy lane.
      val credits = if (isHardCilk && p.entry.fifoWords == 0) 1 else fifo / unit

      val candidates = e.outputs.flatMap(_.ports)
      require(candidates.nonEmpty, s"$label: '${e.key}' has no PL output that could return credits for '${port.name}'")
      val creditPort =
        if (p.entry.creditReturnPort.nonEmpty) p.entry.creditReturnPort
        else candidates.find(_.isRw).orElse(candidates.find(_.name == "argOut")).getOrElse(candidates.head).name
      require(candidates.exists(_.name == creditPort),
        s"$label: '${e.key}' has no output '$creditPort' to return credits. Available: ${candidates.map(_.name).mkString(", ")}")

      group(p, e, port.name, index, chunk, "plToAie", port.width, port.kind).copy(
        mode = if (port.streamMode) AiePlioSharingMode.Stream else AiePlioSharingMode.Single,
        sourceSubPEName = port.producer, creditCapacity = credits, initialCredits = credits, creditReturnPort = creditPort,
        aieFifoDepth = fifo, segmentBeats = segmentBeats, lengthDriven = port.streamMode,
        lanesPerInput = if (isHardCilk) math.min(p.entry.lanes, view.lanesPerPE(p.task)) else 1)
    }

  private def buildOutputGroups(p: SharedPlio): Vector[AIEPlioPhysicalSharingGroupDescriptor] =
    for {
      chunk <- (0 until laneCount(p.task) / p.entry.lanes).toVector
      ((e, stream), index) <- p.outs.zipWithIndex
    } yield {
      val kind =
        if (isTagged(e, stream)) AiePlioSourceKind.PackedOutput
        else if (stream.ports.head.isRw) AiePlioSourceKind.RwRequest
        else AiePlioSourceKind.HardCilkOutput
      group(p, e, stream.name, index, chunk, "aieToPl",
        if (kind == AiePlioSourceKind.PackedOutput) 32 else stream.ports.head.width, kind)
    }
}
