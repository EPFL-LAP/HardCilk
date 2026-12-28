package SoftwareUtil.aie
import Descriptors._
import java.io.PrintWriter
import scala.collection.mutable
import aiehelpers.StreamSplitterPlan

object ConnectivityTemplate {
	private case class HelperKernelDef(
			kernelName: String,
			instanceName: String,
			subPEName: String,
			taskName: String,
			taskPeCount: Int,
			requestType: String,
			mode: String,
			portWidth: Int,
			nextSubPE: Option[String]
	)

	private case class TaskOutputDef(
			taskName: String,
			peIndex: Int,
			portType: String,
			bitWidth: Int
	)

	private case class StreamSplitterDef(
			kernelName: String,
			instanceName: String,
			taskName: String,
			peIndex: Int,
			aieEndpointName: String,
			aiePortType: String,
				outputPortTypes: Seq[String],
				outputWidths: Seq[Int],
				creditGroups: Seq[AIEPlioPhysicalSharingGroupDescriptor],
				physicalPortName: String
	)

	private case class OutputRouteDef(
			taskName: String,
			peIndex: Int,
			aieEndpointName: String,
			portType: String,
			bitWidth: Int,
			sink: String
	)

	private case class OrderedSubPEEndpointDef(
			name: String,
			normalizedName: String,
			nextSubPE: Option[String],
			taskInputPorts: Seq[String],
			taskOutputPorts: Seq[String]
	)

	private case class TaskAieEndpointDef(
			defaultInputEndpoint: String,
			defaultOutputEndpoint: String,
			inputByPort: Map[String, String],
			outputByPort: Map[String, String]
	)

	def generateConnectivityCfg(descriptor: FullSysGenDescriptor, projectFolder: String): Unit = {
		val hardCilkKernelName = s"${descriptor.name}"
		val hardCilkInstance = s"${hardCilkKernelName}_1"
		val aieEndpointByTask = buildAieEndpointByTask(descriptor)
		val helperKernels = buildHelperKernelDefs(descriptor)
		val streamSplitters = buildStreamSplitterDefs(descriptor, aieEndpointByTask, helperKernels)
		val hardCilkAxiPortCount = getHardCilkAxiPortCount(descriptor)

		val sectionConnectivity =
			Seq("[connectivity]") ++
				buildNkLines(hardCilkKernelName, hardCilkInstance, helperKernels, streamSplitters) ++
				Seq("") ++
				buildSpLines(hardCilkInstance, helperKernels, hardCilkAxiPortCount) ++
				Seq("") ++
				buildTaskConnections(descriptor, hardCilkInstance, streamSplitters, aieEndpointByTask, helperKernels) ++
				(if (helperKernels.nonEmpty) Seq("") ++ buildSubPEConnections(descriptor, hardCilkInstance, helperKernels) else Seq.empty)

		val writer = new PrintWriter(s"$projectFolder/connectivity.cfg")
		try {
			writer.write(sectionConnectivity.mkString("\n") + "\n")
		} finally {
			writer.close()
		}
	}

	private def buildHelperKernelDefs(descriptor: FullSysGenDescriptor): List[HelperKernelDef] = {
		val taskMap = descriptor.taskDescriptors.map(t => t.name -> t).toMap
		val instanceCounterByBase = scala.collection.mutable.Map[String, Int]().withDefaultValue(0)

		// Sort by key for stable output.
		descriptor.subPEList.toList.sortBy(_._1).flatMap { case (subPEName, subPE) =>
			subPE.rwRequest.map { req =>
				val task = taskMap(subPE.peName)
				val replicationCount = task.numProcessingElements
				val kernelName = helperKernelName(req.`type`, req.mode, req.portWidth, replicationCount)
				val instanceBase = helperInstanceBase(req.`type`, req.mode, req.portWidth, replicationCount)
				instanceCounterByBase(instanceBase) += 1
				val instanceName = s"${instanceBase}_${instanceCounterByBase(instanceBase)}"

				HelperKernelDef(
					kernelName = kernelName,
					instanceName = instanceName,
					subPEName = subPEName,
					taskName = subPE.peName,
					taskPeCount = task.numProcessingElements,
					requestType = req.`type`,
					mode = req.mode,
					portWidth = req.portWidth,
					nextSubPE = req.nextsubPE
				)
			}
		}
	}

	private def helperInstanceBase(requestType: String, mode: String, portWidth: Int, replicationCount: Int): String = {
		(requestType, mode) match {
			case ("read", "single")  => s"ReadSingle_${portWidth}_${replicationCount}"
			case ("read", "stream")  => s"ReadStream_${portWidth}_${replicationCount}"
			case ("write", "single") => s"WriteSingle_${portWidth}_${replicationCount}"
			case ("write", "stream") => s"WriteStream_${portWidth}_${replicationCount}"
			case _ =>
				throw new IllegalArgumentException(s"Unsupported rwRequest combination: type=$requestType mode=$mode")
		}
	}

	private def helperKernelName(requestType: String, mode: String, portWidth: Int, replicationCount: Int): String =
		helperInstanceBase(requestType, mode, portWidth, replicationCount)

	private def buildNkLines(
			hardCilkKernelName: String,
			hardCilkInstance: String,
			helperKernels: List[HelperKernelDef],
			streamSplitters: Seq[StreamSplitterDef]
	): Seq[String] = {
		val nkHardCilk = Seq(s"nk=$hardCilkKernelName:1:$hardCilkInstance")

		nkHardCilk
	}

	private def buildSpLines(
			hardCilkInstance: String,
			helperKernels: List[HelperKernelDef],
			hardCilkAxiPortCount: Int
	): Seq[String] = {
		val hardCilkSPs = (0 until hardCilkAxiPortCount).map(i => s"sp=$hardCilkInstance.m_axi_${f"$i%02d"}:MC_NOC0")
		hardCilkSPs
	}

	private def getHardCilkAxiPortCount(descriptor: FullSysGenDescriptor): Int = {
		val numHBMPorts = if (descriptor.maximumAXIPorts > 0) descriptor.maximumAXIPorts else 6

		// Match HasHBMInterconnect grouping at descriptor level to estimate exported non-empty m_axi ports.
		val interfacesPE = getEstimatedPEInterfacesCount(descriptor)
		val interfacesScheduler = descriptor.taskDescriptors.map(task => task.getNumServers("scheduler") + task.spawnServersCount).sum
		val interfacesClosureAllocator = descriptor.taskDescriptors
			.filter(task => descriptor.getPortCount("spawnNext", task.name) > 0)
			.map(_.getNumServers("allocator"))
			.sum
		val interfacesArgumentNotifier = descriptor.taskDescriptors
			.filter(task => descriptor.getPortCount("sendArgument", task.name) > 0)
			.map(_.getNumServers("argumentNotifier") * 2)
			.sum
		val interfacesMemoryAllocator = descriptor.taskDescriptors
			.filter(task => descriptor.getPortCount("mallocIn", task.name) > 0)
			.map(_.getNumServers("memoryAllocator"))
			.sum
		val interfacesRemoteMemAccess = descriptor.taskDescriptors
			.count(task => task.generateArgOutWriteBuffer && (descriptor.mFPGASimulation || descriptor.mFPGASynth))

		val totalPorts =
			interfacesPE + interfacesMemoryAllocator + interfacesScheduler + interfacesClosureAllocator + interfacesArgumentNotifier + interfacesRemoteMemAccess

		if (totalPorts <= 0) {
			0
		} else {
			val numPortsPerMux = totalPorts.toDouble / numHBMPorts.toDouble
			val peMux = math.max(1, math.ceil(interfacesPE.toDouble / numPortsPerMux).toInt)
			val serverMux = math.max(0, numHBMPorts - peMux)

			val pePortsPerMux = if (peMux > 0 && interfacesPE > 0) interfacesPE.toDouble / peMux else 1.0
			val nonEmptyHBM = scala.collection.mutable.Set[Int]()

			if (interfacesPE > 0) {
				(0 until interfacesPE).foreach { idx =>
					val bucket = (idx.toDouble / pePortsPerMux).toInt
					if (bucket >= 0 && bucket < numHBMPorts) {
						nonEmptyHBM += bucket
					}
				}
			}

			val serverInterfaces = interfacesMemoryAllocator + interfacesScheduler + interfacesClosureAllocator + interfacesArgumentNotifier + interfacesRemoteMemAccess
			val serverPortsPerMuxClamped = if (serverInterfaces > 0 && serverMux > 0) serverInterfaces.toDouble / serverMux else 1.0

			if (serverInterfaces > 0 && serverMux > 0) {
				(0 until serverInterfaces).foreach { idx =>
					val bucket = peMux + (idx.toDouble / serverPortsPerMuxClamped).toInt
					if (bucket >= 0 && bucket < numHBMPorts) {
						nonEmptyHBM += bucket
					}
				}
			}

			nonEmptyHBM.size
		}
	}

	private def getEstimatedPEInterfacesCount(descriptor: FullSysGenDescriptor): Int = {
		descriptor.taskDescriptors.map { task =>
			val hasPEModule = task.peHDLPath.nonEmpty

			val peCoreAxi = if (task.hasAXI && hasPEModule) task.numProcessingElements else 0
			val peSpawnNextAxi =
				if ((descriptor.getPortCount("spawnNext", task.name) > 0 || task.generateSpawnNextWriteBuffer) && hasPEModule)
					task.numProcessingElements
				else
					0
			val peArgOutAxi =
				if ((descriptor.getPortCount("sendArgument", task.name) > 0 || task.generateArgOutWriteBuffer) && hasPEModule)
					task.numProcessingElements
				else
					0

			val wbSpawnNextAxi = if (task.generateSpawnNextWriteBuffer && !hasPEModule) task.numProcessingElements else 0
			val wbArgDataAxi = if (task.generateArgOutWriteBuffer && !hasPEModule) task.numProcessingElements else 0
			val peIORwAxi =
				if (!hasPEModule) {
					(if (aiehelpers.LutOpt.enabled("group_readers")) math.min(1, descriptor.subPEList.values.count(sub => sub.peName == task.name && sub.rwRequest.nonEmpty))
					else descriptor.subPEList.values.count(sub => sub.peName == task.name && sub.rwRequest.nonEmpty)) * task.numProcessingElements
				} else {
					0
				}

			// merge_wb: argument write-back shares its PE replica's single PeIO master.
			val mergedWbArgDataAxi =
			  if (aiehelpers.LutOpt.enabled("merge_wb") && peIORwAxi == wbArgDataAxi) wbArgDataAxi else 0
			peCoreAxi + peSpawnNextAxi + peArgOutAxi + wbSpawnNextAxi + wbArgDataAxi + peIORwAxi - mergedWbArgDataAxi
		}.sum
	}

	private def buildTaskConnections(
			descriptor: FullSysGenDescriptor,
			hardCilkInstance: String,
			streamSplitters: Seq[StreamSplitterDef],
			aieEndpointByTask: Map[String, TaskAieEndpointDef],
			helperKernels: List[HelperKernelDef]
	): Seq[String] = {
		val peCountsByTask = descriptor.taskDescriptors.map(t => t.name -> t.numProcessingElements).toMap
		val hcPeConnections = descriptor.getSystemConnectionsDescriptor().connections.flatMap { connection =>
			val src = connection.srcPort
			val dst = connection.dstPort

			if (src.parentType == "HardCilk" && dst.parentType == "PE") {
				Some((dst.parentName, dst.parentIndex, dst.portType, false))
			} else if (src.parentType == "PE" && dst.parentType == "HardCilk") {
				Some((src.parentName, src.parentIndex, src.portType, true))
			} else {
				None
			}
		}

		val directInputConnections = hcPeConnections
			.filter(!_._4)
			.filterNot { case (taskName, peIndex, pePortType, _) =>
				descriptor.expandedAiePlioSharingGroups.exists(group =>
					group.sourceKind == AiePlioSourceKind.HardCilkInput &&
					group.taskName == taskName &&
					group.peIndices.contains(peIndex) &&
					group.portName == pePortType
				)
			}
			.distinct
			.map { case (taskName, peIndex, pePortType, fromPeToHardCilk) =>
				val taskEndpoints = aieEndpointByTask.getOrElse(taskName, TaskAieEndpointDef(taskName, taskName, Map.empty, Map.empty))
				val aieTaskName = resolveInputEndpoint(taskEndpoints, pePortType)
				val peCount = peCountsByTask.getOrElse(taskName, 1)
				val peSuffix = suffixForPe(peIndex, peCount)
				val bindPort = s"$hardCilkInstance.BindTo_PE_${taskName}_${peIndex}_${pePortType}"
				val aiePort = s"ai_engine_0.PLIO_${aieTaskName}${peSuffix}_${pePortType}"

				s"sc=$bindPort:$aiePort"
			}

		val outputConnections = buildTaskOutputConnections(descriptor, hardCilkInstance, aieEndpointByTask, streamSplitters, helperKernels)
		val sharedInputConnections = descriptor.expandedAiePlioSharingGroups.filter(_.direction == "plToAie").map { group =>
			s"sc=$hardCilkInstance.${group.effectivePhysicalPortName}:ai_engine_0.PLIO_${group.effectivePhysicalPortName}"
		}

		(directInputConnections ++ sharedInputConnections ++
          descriptor.expandedAiePlioSharingGroups.filter(_.direction == "aieToPl").map { group =>
            s"sc=ai_engine_0.PLIO_${group.effectivePhysicalPortName}:$hardCilkInstance.${group.effectivePhysicalPortName}"
          } ++ outputConnections)
			.distinct
			.sorted
	}

	private def buildTaskOutputConnections(
			descriptor: FullSysGenDescriptor,
			hardCilkInstance: String,
			aieEndpointByTask: Map[String, TaskAieEndpointDef],
			streamSplitters: Seq[StreamSplitterDef],
			helperKernels: List[HelperKernelDef]
	): Seq[String] = {
		val hardCilkRoutes = collectTaskOutputs(descriptor).map { out =>
			val taskEndpoints = aieEndpointByTask.getOrElse(out.taskName, TaskAieEndpointDef(out.taskName, out.taskName, Map.empty, Map.empty))
			val endpointName = resolveOutputEndpoint(taskEndpoints, out.portType)
			OutputRouteDef(
				taskName = out.taskName,
				peIndex = out.peIndex,
				aieEndpointName = endpointName,
				portType = out.portType,
				bitWidth = out.bitWidth,
				sink = s"$hardCilkInstance.BindTo_PE_${out.taskName}_${out.peIndex}_${out.portType}"
			)
		}

		val rwRoutes = collectRWOutputRoutes(helperKernels, hardCilkInstance)
		val allRoutes = hardCilkRoutes ++ rwRoutes

		val splitterByTaskPePort = streamSplitters.flatMap { s =>
			s.outputPortTypes.map(port => (s.taskName, s.peIndex, s.aieEndpointName, port) -> s)
		}.toMap

		val sharedOutputs = descriptor.expandedAiePlioSharingGroups.filter(_.direction == "aieToPl")
          .flatMap(g => g.peIndices.map(i => (g.taskName, i, g.portName))).toSet

        val routedConnections = allRoutes.filterNot(r =>
          sharedOutputs.contains((r.taskName, r.peIndex, r.portType))).flatMap { route =>
			val task = descriptor.taskDescriptors.find(_.name == route.taskName)
			val peCount = task.map(_.numProcessingElements).getOrElse(1)
			val peSuffix = suffixForPe(route.peIndex, peCount)
			val aiePort = s"ai_engine_0.PLIO_${route.aieEndpointName}${peSuffix}_${route.portType}"

			splitterByTaskPePort.get((route.taskName, route.peIndex, route.aieEndpointName, route.portType)) match {
				case Some(_) => Seq.empty
				case None =>
					Seq(s"sc=$aiePort:${route.sink}")
			}
		}

		val physicalConnections = streamSplitters.map { splitter =>
			val task = descriptor.taskDescriptors.find(_.name == splitter.taskName)
			val peCount = task.map(_.numProcessingElements).getOrElse(1)
			val peSuffix = suffixForPe(splitter.peIndex, peCount)
			val aiePort = s"ai_engine_0.PLIO_${splitter.aieEndpointName}${peSuffix}_${splitter.aiePortType}"
			val packedGroup = descriptor.expandedAiePlioSharingGroups.find { group =>
              group.sourceKind == AiePlioSourceKind.PackedOutput &&
              group.taskName == splitter.taskName && group.portName == splitter.aiePortType &&
              group.subPEName.toLowerCase.replaceAll("[^a-z0-9_]", "") == splitter.aieEndpointName &&
              group.peIndices.contains(splitter.peIndex)
            }
            val source = packedGroup.map(g =>
              s"$hardCilkInstance.${g.name}_packed_${splitter.peIndex}").getOrElse(aiePort)
            if (packedGroup.nonEmpty) "" else if (packedGroup.nonEmpty) "" else s"sc=$source:$hardCilkInstance.${splitter.physicalPortName}"
		}
		routedConnections ++ physicalConnections.filter(_.nonEmpty)
	}

	private def buildStreamSplitterDefs(
			descriptor: FullSysGenDescriptor,
			aieEndpointByTask: Map[String, TaskAieEndpointDef],
			helperKernels: List[HelperKernelDef]
	): Seq[StreamSplitterDef] = {
		return StreamSplitterPlan.groups(descriptor).zipWithIndex.map { case (group, index) =>
			StreamSplitterDef(
				kernelName = s"StreamSplitter_${group.outputWidths.mkString("_")}",
				instanceName = s"internal_${index}",
				taskName = group.taskName,
				peIndex = group.peIndex,
				aieEndpointName = group.endpointName,
				aiePortType = group.aiePortType,
				outputPortTypes = group.dataRoutes.map(_.portType),
				outputWidths = group.outputWidths,
				creditGroups = group.creditGroups,
				physicalPortName = group.physicalPortName
			)
		}
	}

	private def collectTaskOutputs(descriptor: FullSysGenDescriptor): Seq[TaskOutputDef] = {
		val directOutputs = descriptor.getSystemConnectionsDescriptor().connections.flatMap { connection =>
			val src = connection.srcPort
			val dst = connection.dstPort
			if (src.parentType == "PE" && dst.parentType == "HardCilk") {
				Some(TaskOutputDef(src.parentName, src.parentIndex, src.portType, connection.bitWidth))
			} else {
				None
			}
		}

		val writeBufferOutputs = descriptor.taskDescriptors.flatMap { task =>
			val spawnNextWidth = getSpawnNextBundleWidthBits(descriptor, task)
			val argDataOutWidth = getArgDataOutBundleWidthBits(descriptor, task)
			(0 until task.numProcessingElements).flatMap { peIndex =>
				val argDataOut =
					if (task.generateArgOutWriteBuffer) Some(TaskOutputDef(task.name, peIndex, "argDataOut", argDataOutWidth)) else None
				val spawnNext =
					if (task.generateSpawnNextWriteBuffer) Some(TaskOutputDef(task.name, peIndex, "spawnNext", spawnNextWidth)) else None
				Seq(argDataOut, spawnNext).flatten
			}
		}

		(directOutputs ++ writeBufferOutputs)
			.groupBy(out => (out.taskName, out.peIndex, out.portType))
			.map(_._2.head)
			.toSeq
	}

	private def outputPortPriority(portType: String): Int = {
		portType match {
			case "taskOut" => 0
			case "taskOutGlobal" => 1
			case "argOut" => 2
			case "closureOut" => 3
			case "mallocOut" => 4
			case "argDataOut" => 5
			case "spawnNext" => 6
			case _ => 100
		}
	}

	private def getSpawnNextDataWidthBits(descriptor: FullSysGenDescriptor, task: TaskDescriptor): Int = {
		descriptor.spawnNextList
			.get(task.name)
			.map(_.flatMap(target => descriptor.taskDescriptors.find(_.name == target).map(_.widthTask)))
			.filter(_.nonEmpty)
			.map(_.max)
			.getOrElse(task.widthTask)
	}

	private def getSpawnNextBundleWidthBits(descriptor: FullSysGenDescriptor, task: TaskDescriptor): Int = {
		val wAddr = descriptor.widthAddress
		val wData = getSpawnNextDataWidthBits(descriptor, task)
		val wAllow = if (task.variableSpawn) 0 else 32
		val nAllow = 1 + descriptor.spawnList.getOrElse(task.name, List.empty).count(_ != task.name)
		val totalSize = wAddr + wData + 32 + nAllow * wAllow
		nextPow2(totalSize)
	}

	private def getArgDataOutDataWidthBits(descriptor: FullSysGenDescriptor, task: TaskDescriptor): Int = {
			if (task.generateArgOutWriteBuffer) {
			task.argumentSizeList.headOption.getOrElse(0)
		} else {
			0
		}
	}

	private def getArgDataOutBundleWidthBits(descriptor: FullSysGenDescriptor, task: TaskDescriptor): Int = {
		val wAddr = descriptor.widthAddress
		val wData = getArgDataOutDataWidthBits(descriptor, task)
		val wAllow = 32
		val nAllow = 1
		val totalSize = wAddr + wData + 32 + nAllow * wAllow
		nextPow2(totalSize)
	}

	private def nextPow2(value: Int): Int = {
		var x = 1
		while (x < value) x = x << 1
		x
	}

	private def buildSubPEConnections(
			descriptor: FullSysGenDescriptor,
			hardCilkInstance: String,
			helperKernels: List[HelperKernelDef]
	): Seq[String] = {
		helperKernels.flatMap { k =>
			(0 until k.taskPeCount).flatMap { peIndex =>
				val peSuffix = suffixForPe(peIndex, k.taskPeCount)

				if (k.requestType == "read") {
					val responseIsShared = descriptor.expandedAiePlioSharingGroups.exists { group =>
						group.sourceKind == AiePlioSourceKind.ReadResponse &&
						group.sourceSubPEName == k.subPEName &&
						group.peIndices.contains(peIndex)
					}

					val chain = k.nextSubPE.filterNot(_ => responseIsShared).map { nextName =>
						val nextSubPE = normalizeName(nextName)
						val inPort =
							if (k.mode == "stream") s"readStream${k.portWidth}In"
							else s"readSingle${k.portWidth}In"

						s"sc=$hardCilkInstance.${rwTopPortName(k.subPEName, peIndex, "sinkResult")}:ai_engine_0.PLIO_${nextSubPE}${peSuffix}_$inPort"
					}

					chain.toSeq
				} else {
					Seq.empty
				}
			}
		}
	}

	private def collectRWOutputRoutes(helperKernels: List[HelperKernelDef]): Seq[OutputRouteDef] = {
		helperKernels.flatMap { helper =>
			val endpointName = normalizeName(helper.subPEName)
			val portType = helperOutputPortName(helper)
			val bitWidth = helperSourceTaskWidth(helper)
			(0 until helper.taskPeCount).map { peIndex =>
				OutputRouteDef(
					taskName = helper.taskName,
					peIndex = peIndex,
					aieEndpointName = endpointName,
					portType = portType,
					bitWidth = bitWidth,
					sink = ""
				)
			}
		}
	}

	private def collectRWOutputRoutes(
			helperKernels: List[HelperKernelDef],
			hardCilkInstance: String
	): Seq[OutputRouteDef] = {
		helperKernels.flatMap { helper =>
			val endpointName = normalizeName(helper.subPEName)
			val portType = helperOutputPortName(helper)
			val bitWidth = helperSourceTaskWidth(helper)
			(0 until helper.taskPeCount).map { peIndex =>
				OutputRouteDef(
					taskName = helper.taskName,
					peIndex = peIndex,
					aieEndpointName = endpointName,
					portType = portType,
					bitWidth = bitWidth,
					sink = s"$hardCilkInstance.${rwTopPortName(helper.subPEName, peIndex, "sourceTask")}"
				)
			}
		}
	}

	private def helperOutputPortName(helper: HelperKernelDef): String = {
		(helper.requestType, helper.mode) match {
			case ("read", "single")  => s"readSingle${helper.portWidth}Out"
			case ("read", "stream")  => s"readStream${helper.portWidth}Out"
			case ("write", "single") => s"writeSingle${helper.portWidth}Out"
			case ("write", "stream") => s"writeStream${helper.portWidth}Out"
			case _ => throw new IllegalArgumentException(s"Unsupported rwRequest combination: type=${helper.requestType} mode=${helper.mode}")
		}
	}

	private def helperSourceTaskWidth(helper: HelperKernelDef): Int = {
		val addressWidth = 64
		(helper.requestType, helper.mode) match {
			case ("read", "single")  => addressWidth
			case ("read", "stream")  => paddedTo64(addressWidth + 32)
			case ("write", "single") => paddedTo64(addressWidth + helper.portWidth)
			case ("write", "stream") => paddedTo64(addressWidth + helper.portWidth)
			case _ => throw new IllegalArgumentException(s"Unsupported rwRequest combination: type=${helper.requestType} mode=${helper.mode}")
		}
	}

	private def paddedTo64(width: Int): Int =
		width + ((64 - (width % 64)) % 64)

	private def rwTopPortName(subPEName: String, peIndex: Int, suffix: String): String =
		s"${subPEName}_${peIndex}_$suffix"

	private def getNonLastEndpointsByTask(descriptor: FullSysGenDescriptor): Map[String, Set[String]] = {
		descriptor.taskDescriptors.map { task =>
			val orderedSubPEs = getOrderedSubPEEndpointsForTask(descriptor, task.name)
			val nonLast = if (orderedSubPEs.length > 1) orderedSubPEs.dropRight(1).map(_.normalizedName).toSet else Set.empty[String]
			task.name -> nonLast
		}.toMap
	}

	private def buildAieEndpointByTask(descriptor: FullSysGenDescriptor): Map[String, TaskAieEndpointDef] = {
		descriptor.taskDescriptors.map { task =>
			val orderedSubPEs = getOrderedSubPEEndpointsForTask(descriptor, task.name)
			if (orderedSubPEs.nonEmpty) {
				val inputByPort = mutable.Map[String, String]()
				val outputByPort = mutable.Map[String, String]()

				orderedSubPEs.foreach { sub =>
					sub.taskInputPorts.foreach { port =>
						inputByPort(port) = sub.normalizedName
					}
					sub.taskOutputPorts.foreach { port =>
						outputByPort(port) = sub.normalizedName
					}
				}

				task.name -> TaskAieEndpointDef(
					defaultInputEndpoint = orderedSubPEs.head.normalizedName,
					defaultOutputEndpoint = orderedSubPEs.last.normalizedName,
					inputByPort = inputByPort.toMap,
					outputByPort = outputByPort.toMap
				)
			} else {
				task.name -> TaskAieEndpointDef(task.name, task.name, Map.empty, Map.empty)
			}
		}.toMap
	}

	private def getOrderedSubPEEndpointsForTask(descriptor: FullSysGenDescriptor, taskName: String): Seq[OrderedSubPEEndpointDef] = {
		val subpes = descriptor.subPEList
			.toSeq
			.filter { case (_, sub) => sub.peName == taskName }
			.map { case (name, sub) =>
				OrderedSubPEEndpointDef(
					name = name,
					normalizedName = normalizeName(name),
					nextSubPE = sub.rwRequest.flatMap(_.nextsubPE),
					taskInputPorts = sub.taskInputPorts,
					taskOutputPorts = sub.taskOutputPorts
				)
			}

		if (subpes.isEmpty) {
			Seq.empty
		} else {
			val byName = subpes.map(s => s.name -> s).toMap
			val incomingTargets = subpes.flatMap(_.nextSubPE).toSet
			val heads = subpes.filterNot(s => incomingTargets.contains(s.name)).sortBy(_.name)

			val ordered = mutable.ArrayBuffer[OrderedSubPEEndpointDef]()
			val visited = mutable.Set[String]()

			def walk(start: OrderedSubPEEndpointDef): Unit = {
				var current = Option(start)
				while (current.nonEmpty && !visited.contains(current.get.name)) {
					val value = current.get
					ordered += value
					visited += value.name
					current = value.nextSubPE.flatMap(byName.get)
				}
			}

			heads.foreach(walk)
			subpes.sortBy(_.name).filterNot(s => visited.contains(s.name)).foreach(walk)
			ordered.toSeq
		}
	}

	private def resolveInputEndpoint(taskEndpoints: TaskAieEndpointDef, portType: String): String =
		taskEndpoints.inputByPort.getOrElse(portType, taskEndpoints.defaultInputEndpoint)

	private def resolveOutputEndpoint(taskEndpoints: TaskAieEndpointDef, portType: String): String =
		taskEndpoints.outputByPort.getOrElse(portType, taskEndpoints.defaultOutputEndpoint)

	private def suffixForPe(peIndex: Int, peCount: Int): String =
		if (peCount > 1) s"_$peIndex" else ""

	private def normalizeName(value: String): String =
		value.toLowerCase.replaceAll("[^a-z0-9_]", "")
}
