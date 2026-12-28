package HardCilk

import chext.amba.{axi4, axi4s}
import axi4s.Casts._
import chext.{elasticnew => e}
import e.ConnectOp._
import chisel3._
import chisel3.experimental.prefix
import Descriptors._
import Scheduler._
import Allocator._
import ArgumentNotifier._
import HLSHelpers._
import Util.HardCilkUtil._
import Util._


/**
 * Companion object to hold helper classes
 */
object HardCilkBuilder {
  case class PortToExport(
      subsystemPortDescriptor: PortDescriptor,
      pePortDescriptor: PortDescriptor,
      isSource: Boolean,
      // Set when the port belongs to lane logic and not to a subsystem.
      physicalPort: Option[Data] = None
  )
}

/**
 * A pure Scala helper that describes how to assemble the HardCilk system.
 */
class HardCilkBuilder(desc: FullSysGenDescriptor, debug: Boolean, argCutCount: Int) {

  import HardCilkBuilder.PortToExport

  // Allow channels follow the PE outputs: taskOut (when present), then each
  // taskOutGlobal in spawn-list order. Use the destination task's payload width.
  private val spawnNextAllowConnections = desc.getSystemConnectionsDescriptor().connections
    .filter { connection =>
      val port = connection.srcPort
      port.parentType == "PE" && port.parentIndex == 0 &&
        (port.portType == "taskOut" || port.portType == "taskOutGlobal")
    }
    .groupBy(_.srcPort.parentName)

  case class SubsystemBlueprint(
      peFactories: Map[String, () => Seq[VitisWriteBufferModule]],
      schedulerFactories: Map[String, () => Scheduler],
      allocatorFactories: Map[String, () => Allocator],
      argNotifierFactories: Map[String, () => ArgumentNotifier],
      memAllocatorFactories: Map[String, () => Allocator],
      spawnNextWBFactories: Map[String, () => Seq[WriteBuffer]],
      sendArgumentWBFactories: Map[String, () => Seq[WriteBuffer]],
      remoteStreamToMemFactories: Map[String, () => RemoteStreamToMem]
  )

  /** defineBlueprint() remains unchanged */
  def defineBlueprint(): SubsystemBlueprint = {

    val peFactories = desc.taskDescriptors
      .filter(task => task.peHDLPath.nonEmpty)
      .map { task =>
        task.name -> (() => VitisModuleFactory(task, desc))
      }.toMap

    val schedulerFactories = desc.taskDescriptors.map { task =>
      task.name -> (() => new Scheduler(
        addrWidth = desc.widthAddress,
        taskWidth = task.widthTask,
        queueDepth = task.getCapacityPhysicalQueue("scheduler"),
        peCount = task.numProcessingElements,
        spawnsItself = desc.selfSpawnedCount(task.name) > 0,
        peCountGlobalTaskIn = desc.getPortCount("spawn", task.name),
        argRouteServersNumber = task.getNumServers("argumentNotifier"),
        schedulerServersNumber = task.getNumServers("scheduler"),
        pePortWidth = task.widthTask,
        peType = task.name,
        debug = debug,
        spawnerServerNumber = task.spawnServersCount,
        argRouteServersCreateTasks = task.sidesConfigs.length > 2,
        taskId = task.taskId,
        mfpgaSupport = desc.mFPGASimulation || desc.mFPGASynth
      ))
    }.toMap

    val allocatorFactories = desc.taskDescriptors
      .filter(t => desc.getPortCount("spawnNext", t.name) > 0)
      .map { task =>
        task.name -> (() => new Allocator(
          addrWidth = desc.widthAddress,
          peCount = desc.getPortCount("spawnNext", task.name),
          vcasCount = task.getNumServers("allocator"),
          queueDepth = task.getCapacityPhysicalQueue("allocator"),
          pePortWidth = 64 // <-- HARDCODED
        ))
      }.toMap

    val argNotifierFactories = desc.taskDescriptors
      .filter(t => desc.getPortCount("sendArgument", t.name) > 0)
      .map { task =>
        task.name -> (() => new ArgumentNotifier(
          addrWidth =
            if (task.variableSpawn)
              (34 + desc.widthContCounter + 6)
            else
              desc.widthAddress,
          taskWidth = task.widthTask,
          queueDepth = task.getCapacityPhysicalQueue("argumentNotifier"),
          peCount = desc.getPortCount("sendArgument", task.name),
          argRouteServersNumber = task.getNumServers("argumentNotifier"),
          contCounterWidth = desc.widthContCounter,
          pePortWidth = 64, // <-- HARDCODED
          cutCount = argCutCount,
          multiDecrease = task.variableSpawn,
          mfpgaSupport = desc.mFPGASynth || desc.mFPGASimulation,
          taskID = task.taskId
        ))
      }.toMap

    val memAllocatorFactories = desc.taskDescriptors
      .filter(t => desc.getPortCount("mallocIn", t.name) > 0)
      .map { task =>
        task.name -> (() => new Allocator(
          addrWidth = desc.widthAddress,
          peCount = desc.getPortCount("mallocIn", task.name),
          vcasCount = task.getNumServers("memoryAllocator"),
          queueDepth = task.getCapacityPhysicalQueue("memoryAllocator"),
          pePortWidth = 64 // <-- HARDCODED
        ))
      }.toMap


    /**
      * Create a factory of spawnNext write buffers
      * Conditions to create write buffers:
      * 1. Task has a PE HDL path which is empty
      * 2. task.generateSpawnNextWriteBuffer is true
      * 3. The task issues a spawnNext of another task type
      * We create one write buffer per lane (one lane per PE without `duplicate`)
      */

    val spawnNextWBFactories = desc.taskDescriptors
      .filter { task =>
        task.peHDLPath.isEmpty &&
        task.generateSpawnNextWriteBuffer
      }
      .map { task =>
        task.name -> (() => {
          val wbSeq = scala.collection.mutable.ArrayBuffer[WriteBuffer]()
          for (_ <- 0 until task.numProcessingElements * task.duplicate) {
            val wb = Module(new WriteBuffer(
              new WriteBufferConfig(
                wAddr = desc.widthAddress,
                wData = desc.spawnNextList(task.name).map(tn => desc.taskDescriptors.find(_.name == tn).get.widthTask).max, // this assumes a single spawnNext type per task
                wAllow = (if (task.variableSpawn) 0 else 32), // <-- 32 is HARDCODED
                wAllowData = spawnNextAllowConnections.getOrElse(task.name, Seq.empty).map(_.bitWidth)
              )
            ))
            wbSeq += wb
          }
          wbSeq.toSeq
        })
      }.toMap

    val sendArgumentWBFactories = desc.taskDescriptors
      .filter { task =>
        task.peHDLPath.isEmpty &&
        task.generateArgOutWriteBuffer
      }
      .map { task =>
        task.name -> (() => {
          val wbSeq = scala.collection.mutable.ArrayBuffer[WriteBuffer]()
          for (_ <- 0 until task.numProcessingElements * task.duplicate) {
            val wb = Module(new WriteBuffer(
              new WriteBufferConfig(
                wAddr = desc.widthAddress,
                wData = task.argumentSizeList.max, // We currently assume a single argument type per task
                wAllow = 32,
                wAllowData = Seq(64) // Size of the argument notification address
              )
            ))
            wbSeq += wb
          }
          wbSeq.toSeq
        })
      }.toMap

    val remoteStreamToMemFactories = desc.taskDescriptors
      .filter { task =>
        task.generateArgOutWriteBuffer &&
        (desc.mFPGASimulation || desc.mFPGASynth)
      }
      .map { task =>
        task.name -> (() => {
          val remoteStreamToMem = new RemoteStreamToMem(
            new RemoteStreamToMemConfig(
              addressWidth = 64,
              localModulesCount = task.numProcessingElements,
              taskId = task.taskId,
              axiDataWidth = task.argumentSizeList.head
            ))
          remoteStreamToMem
        })
      }.toMap

    SubsystemBlueprint(
      peFactories,
      schedulerFactories,
      allocatorFactories,
      argNotifierFactories,
      memAllocatorFactories,
      spawnNextWBFactories,
      sendArgumentWBFactories,
      remoteStreamToMemFactories
    )
  }

  // <-- Removed the private getPhysicalPort helper function -->

  /**
   * Pure wiring logic — connects instantiated modules.
   *
   * PE indices in the returned pePortDescriptors are lanes. A task without
   * `duplicate` has one lane per PE, so lane and PE index are the same.
   */
  def connectSubsystems(
      scheds: Map[String, Scheduler],
      allocs: Map[String, Allocator],
      notifiers: Map[String, ArgumentNotifier],
      memAllocs: Map[String, Allocator],
      pes: Map[String, Seq[VitisWriteBufferModule]],
      spawnNextWBs: Map[String, Seq[WriteBuffer]],
      sendArgumentWBs: Map[String, Seq[WriteBuffer]]
  ): Seq[PortToExport] = {

    /** Offers one HardCilk output to the lanes of a PE. A packet mux that serves
      * several lanes counts as one receiver, named after its first lane.
      */
    def exportToLanes(connection: ConnectionDescriptor): Seq[PortToExport] = {
      val PortDescriptor(taskName, _, pe, _, _) = connection.dstPort
      val lanes = desc.lanesPerPE(taskName)
      val step = if (desc.usesLanes) desc.lanePlan.lanesPerInput(taskName, connection.dstPort.bindPortType) else 1
      def lanePort(lane: Int) = connection.dstPort.copy(parentIndex = pe * lanes + lane)
      if (step == lanes) Seq(PortToExport(connection.srcPort, lanePort(0), isSource = true))
      else {
        val source = getPhysicalPort(connection.srcPort, scheds, allocs, notifiers, memAllocs, pes, spawnNextWBs, sendArgumentWBs)
          .asInstanceOf[axi4s.Interface]
        val distributor = Module(new aiehelpers.LaneDistributor(source.cfg.wData, lanes / step))
          .suggestName(s"${taskName}_${pe}_${connection.dstPort.bindPortType}_distributor")
        source.asLite :=> distributor.source.asLite
        distributor.sinks.zipWithIndex.map { case (sink, i) =>
          PortToExport(connection.srcPort, lanePort(i * step), isSource = true, Some(sink))
        }
      }
    }

    /** Merges one output of every lane of a PE into its HardCilk input. The lanes
      * stay separate up to here, behind their own write buffers, so each write
      * still releases exactly the tokens of its own lane.
      */
    def collectFromLanes(connection: ConnectionDescriptor, hardCilkPort: Data): Seq[Data] = {
      val PortDescriptor(taskName, _, pe, _, _) = connection.srcPort
      val lanes = desc.lanesPerPE(taskName)
      if (lanes == 1) Seq(hardCilkPort)
      else {
        val sink = hardCilkPort.asInstanceOf[axi4s.Interface]
        prefix(s"${taskName}_${pe}_${connection.srcPort.bindPortType}_collector") {
          val sources = Seq.fill(lanes)(Wire(axi4s.Slave(sink.cfg)))
          val ewireSources = sources.map { source =>
            val ewireSource = e.EWire(chiselTypeOf(sink.asLite.bits))
            source.asLite :=> ewireSource
            ewireSource
          }
          val ewireNext = e.EWire(chiselTypeOf(sink.asLite.bits))
          e.Arbiter(ewireSources, ewireNext, e.Chooser.rr)
          e.SourceBuffer(ewireNext, 2) :=> sink.asLite
          sources
        }
      }
    }

    println(s"[HardCilk:Builder:197] Connecting ${scheds.size} schedulers, ${allocs.size} allocators, ${notifiers.size} notifiers, ${memAllocs.size} memAllocs")

    val portsToExport = new scala.collection.mutable.ArrayBuffer[PortToExport]()

    for (taskName <- scheds.keys) {
      if (notifiers.contains(taskName)) {
        scheds(taskName).connArgumentNotifier <> notifiers(taskName).connStealNtw
      }
    }

    // Exporting s_pkg and m_axi ports of write buffers
    for (taskName <- spawnNextWBs.keys) {
      val peExists = pes.contains(taskName)
      if (!peExists) {
        for (idx <- 0 until spawnNextWBs(taskName).length) {
          // val wb = spawnNextWBs(taskName)(idx)
          portsToExport += PortToExport(
            PortDescriptor(taskName,"spawnNextWB",idx,"s_pkg",0),
            PortDescriptor(taskName,"pe",idx,"spawnNext",0),
            isSource = false
          )
        }
      }
    }

    for (taskName <- sendArgumentWBs.keys) {
      val peExists = pes.contains(taskName)
      if (!peExists) {
        for (idx <- 0 until sendArgumentWBs(taskName).length) {
          // val wb = sendArgumentWBs(taskName)(idx)
          portsToExport += PortToExport(
            PortDescriptor(taskName,"sendArgumentWB",idx,"s_pkg",0),
            PortDescriptor(taskName,"pe",idx,"argDataOut",0),
            isSource = false
          )
        }
      }
    }

    val systemConnectionsDescriptor = desc.getSystemConnectionsDescriptor()

    for (connection <- systemConnectionsDescriptor.connections) {
      val srcIsPE = connection.srcPort.parentType == "PE"
      val dstIsPE = connection.dstPort.parentType == "PE"
      val peName = if (srcIsPE) connection.srcPort.parentName else if (dstIsPE) connection.dstPort.parentName else ""
      val peExists = pes.contains(peName)
      val peIdx = if (srcIsPE) connection.srcPort.parentIndex else if (dstIsPE) connection.dstPort.parentIndex else 0

      println(s"[HardCilkBuilder] Connecting ${connection.srcPort} to ${connection.dstPort} (PE exists: ${peExists})")

      if (srcIsPE && !peExists) {
        val hardcilkPort = getPhysicalPort(connection.dstPort, scheds, allocs, notifiers, memAllocs, pes, spawnNextWBs, sendArgumentWBs)
        val lanes = desc.lanesPerPE(peName)
        collectFromLanes(connection, hardcilkPort).zipWithIndex.foreach { case (lanePort, i) =>
        val lane = peIdx * lanes + i
        val lanePePort = connection.srcPort.copy(parentIndex = lane)
        val spawnNextWB = spawnNextWBs.get(peName).map(_(lane)).orNull
        val sendArgumentWB = sendArgumentWBs.get(peName).map(_(lane)).orNull
        val exportDirectly = PortToExport(connection.dstPort, lanePePort, isSource = false,
          if (lanes == 1) None else Some(lanePort))
        // Connecting WB m_allows to HardCilk and exporting s_allows port
        connection.srcPort.portType match {
          case "taskOut" | "taskOutGlobal" => {
            if (spawnNextWB != null) {
              val allowIndex = spawnNextAllowConnections(peName).indexWhere { allowConnection =>
                val port = allowConnection.srcPort
                port.portType == connection.srcPort.portType && port.portIndex == connection.srcPort.portIndex
              }
              require(allowIndex >= 0, s"No spawn-next allow channel for ${connection.srcPort}")
              spawnNextWB.m_allows(allowIndex) <> lanePort
              portsToExport += PortToExport(PortDescriptor(peName,"spawnNextWB",lane,"s_allows",allowIndex), lanePePort, isSource = false)
            } else {
              portsToExport += exportDirectly
            }
          }
          case "argOut" => {
            if (sendArgumentWB != null) {
              sendArgumentWB.m_allows(0) <> lanePort
              portsToExport += PortToExport(PortDescriptor(peName,"sendArgumentWB",lane,"s_allows",0), lanePePort, isSource = false)
            } else {
              portsToExport += exportDirectly
            }
          }
          case _: String => {
            portsToExport += exportDirectly
          }
        }
        }
      } else if (dstIsPE && !peExists) {
        portsToExport ++= exportToLanes(connection)
      } else {
        try {
          // Calls the helper from HardCilkUtil
          val physicalSourcePort = getPhysicalPort(
            connection.srcPort, scheds, allocs, notifiers, memAllocs, pes, spawnNextWBs, sendArgumentWBs
          )

          // Calls the helper from HardCilkUtil
          val physicalDestinationPort = getPhysicalPort(
            connection.dstPort, scheds, allocs, notifiers, memAllocs, pes, spawnNextWBs, sendArgumentWBs
          )

          physicalSourcePort <> physicalDestinationPort

          // Log the connection
          println("[HardCilk:Builder:237] Connected " +
            s"${connection.srcPort.parentType}(${connection.srcPort.parentName}).${connection.srcPort.portType}.${connection.srcPort.portIndex} " +
            s"--> ${connection.dstPort.parentType}(${connection.dstPort.parentName}).${connection.dstPort.portType}.${connection.dstPort.portIndex}")

        } catch {
          case ex: Exception => {
            println(s"ERROR during connection: ${ex.getMessage}")
            println(s"Failed connection details: ${connection}")
          }
        }
      }
    }

    portsToExport.toSeq
  }
}