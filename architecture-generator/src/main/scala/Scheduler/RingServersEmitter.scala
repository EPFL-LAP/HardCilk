package Scheduler

// Emits SchedulerServer and SpawnerServer on their own, for the ring-buffer
// RTL test (reports/barneshut_20261210/ring_servers_tb).
// args: taskWidth targetDir
object RingServersEmitter extends App {
  private val taskWidth = if (args.nonEmpty) args(0).toInt else 64
  private val targetDir = if (args.length > 1) args(1) else "output/RingServers"
  private val opts = Array("--disable-all-randomization", "--lowering-options=disallowLocalVariables,disallowPackedArrays")
  _root_.circt.stage.ChiselStage.emitSystemVerilogFile(
    new SchedulerServer(
      taskWidth = taskWidth,
      contentionThreshold = 2,
      peCount = 4,
      contentionDelta = 1,
      vasCount = 1,
      sysAddressWidth = 64,
      ignoreRequestSignals = false,
      nBeats = 16
    ),
    Array("--target-dir", targetDir + "/scheduler"),
    opts
  )
  _root_.circt.stage.ChiselStage.emitSystemVerilogFile(
    new SpawnerServer(taskWidth),
    Array("--target-dir", targetDir + "/spawner"),
    opts
  )
}
