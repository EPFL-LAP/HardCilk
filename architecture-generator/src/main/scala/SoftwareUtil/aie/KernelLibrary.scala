package SoftwareUtil.aie

import Descriptors._
import Util.AieLanePlan
import Util.AieLanePlan.{Endpoint, InPort, OutPort, OutStream}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

/** AIE kernel library and kernel templates of a generated project.
  *
  *   - `hardcilk/`: headers that belong to the generator. `<kernel>_ports.h` defines
  *     TASKIN, TASKOUT, ARGOUT, ... for that kernel. How a port reaches the PL (own
  *     PLIO, shared PLIO, tagged stream, credits) is hidden there, so kernels do not
  *     change when the descriptor's sharing does.
  *   - `kernel_templates/`: starting points to copy into `kernels/` and edit.
  */
object KernelLibrary {

  def generate(system: FullSysGenDescriptor, aieFolder: String): Unit = {
    if (system.aiePlioSharingGroups.nonEmpty) return // V11 projects use hardcilk_credit.h
    val view = system.laneView
    val plan =
      try { if (system.usesLanes) system.lanePlan else new AieLanePlan(view) }
      catch {
        // Kernels the AIE cannot implement as described, e.g. with three outputs.
        case e: IllegalArgumentException if !system.usesLanes =>
          println(s"[KernelLibrary] No kernel library: ${e.getMessage}")
          return
      }
    if (plan.endpoints.isEmpty) return

    val library = Files.createDirectories(Paths.get(aieFolder, "hardcilk"))
    val templates = Files.createDirectories(Paths.get(aieFolder, "kernel_templates"))
    val kernels = plan.endpoints.map(e => new Kernel(view, plan, e))
    write(library, "hc_stream.h", streamLibrary)
    write(library, "prototypes.h", "#pragma once\n#include <adf.h>\n\n" + kernels.map(_.prototype + ";\n").mkString)
    kernels.foreach(k => write(library, s"${k.name}_ports.h", k.portsHeader))

    write(templates, "kernels.h", "#pragma once\n#include \"hardcilk/prototypes.h\"\n")
    write(templates, "hc_types.h", typesTemplate(view))
    kernels.foreach { k =>
      write(templates, s"${k.name}.h",
        s"""#pragma once
           |#include "hc_types.h"
           |#include "hardcilk/${k.name}_ports.h"
           |""".stripMargin)
      write(templates, s"${k.name}.cc", k.sourceTemplate)
    }
  }

  private def write(folder: Path, name: String, text: String): Unit =
    Files.writeString(folder.resolve(name), text, StandardCharsets.UTF_8)

  private val portOrder =
    Seq("taskIn", "taskInGlobal", "argIn", "closureIn", "mallocIn",
      "taskOut", "taskOutGlobal", "argOut", "closureOut", "mallocOut", "argDataOut", "spawnNext").zipWithIndex.toMap

  private def rank(port: String): (Int, String) = (portOrder.getOrElse(port, Int.MaxValue), port)

  private class Kernel(view: FullSysGenDescriptor, plan: AieLanePlan, e: Endpoint) {
    val name: String = view.aieEndpointName(e.key)
    private val task = view.taskDescriptors.find(_.name == e.task).get

    // Argument order is the port order of the generated graph (ProjectHeaderTemplate).
    private val inputs: Vector[InPort] = {
      val (task, reads) = e.inputs.partition(_.kind == AiePlioSourceKind.HardCilkInput)
      task.sortBy(p => rank(p.name)) ++ reads.sortBy(_.name)
    }
    private val outputs: Vector[OutStream] = {
      val (reads, others) = e.outputs.partition(_.ports.head.isRw)
      val (merged, single) = others.partition(_.ports.size > 1)
      single.sortBy(s => rank(s.name)) ++
        merged.sortBy(s => view.mergedOutputsOf(e.task).indexOf(s.ports.map(_.name).toList)) ++
        reads.sortBy(_.name)
    }

    private def isPacket(s: OutStream) = plan.isShared(e, s.name)
    private def outType(s: OutStream) = if (isPacket(s)) "output_pktstream" else "output_stream_uint32"

    val prototype: String = {
      val in = (if (e.hasPredecessor) Vector("input_stream_uint32 *taskIn") else Vector.empty) ++
        inputs.map(p => s"input_stream_uint32 *${p.name}")
      val out = (if (e.hasSuccessor) Vector("output_stream_uint32 *forwardOut") else Vector.empty) ++
        outputs.map(s => s"${outType(s)} *${s.name}")
      // in[0], out[0], in[1], out[1]; the graph numbers inputs and outputs separately.
      val args = in.map(Option(_)).zipAll(out.map(Option(_)), None, None).flatMap { case (i, o) => i.toVector ++ o }
      s"void $name(${args.mkString(", ")})"
    }

    /** Statement that gives back the receive slot of an input, or nothing. */
    private def credit(port: InPort): String =
      outputs.flatMap(s => plan.creditTags(e, s).find(_._1 == port.name).map { case (_, tag) =>
        s"hc::send_credit<$tag, ${plan.tagWords(e, s)}>(${s.name});"
      }).headOption.getOrElse("")

    private def send(s: OutStream, p: OutPort, value: String): String = {
      val tag = if (plan.isTagged(e, s)) s.ports.indexOf(p) else -1
      s"hc::send<$tag, ${if (tag < 0) 0 else plan.tagWords(e, s)}, ${p.width / 32}>(${s.name}, $value);"
    }

    private val Rw = """(read|write)(Single|Stream)(\d+)(In|Out)""".r

    /** readSingle32In -> READSINGLEIN, or READSINGLE32IN when two widths need separate names. */
    private def macroName(port: String): String = port match {
      case Rw(kind, mode, width, dir) =>
        val clash = (inputs.map(_.name) ++ outputs.flatMap(_.ports.map(_.name))).count {
          case Rw(k, m, _, d) => (k, m, d) == ((kind, mode, dir))
          case _              => false
        } > 1
        s"$kind$mode${if (clash) width else ""}$dir".toUpperCase
      case _ => port.toUpperCase
    }

    private def burstName(port: String): String = macroName(port).stripSuffix("IN") + "BURST"

    /** The PL cuts a burst into packets of segmentBeats elements, so the end of a packet follows
      * from the count and TLAST, which is slow to read, is not needed.
      */
    private def burstLoop(p: InPort): String = {
      val read = s"hc::receive<${p.width / 32}>(${p.name}, hc_value)"
      if (credit(p).isEmpty) s"for (uint32_t hc_n = (hc_count); hc_n && ($read, true); --hc_n)"
      else {
        val beats = plan.segmentBeats(e, p.name)
        s"for (uint32_t hc_left = (hc_count), hc_n; hc_left; ${credit(p).stripSuffix(";")}) " +
          s"for (hc_n = hc_left < $beats ? hc_left : $beats, hc_left -= hc_n; hc_n && ($read, true); --hc_n)"
      }
    }

    private def inputMacro(p: InPort): String =
      if (p.streamMode)
        s"""// ${p.name}: next ${p.width}-bit element of the running burst.
           |#define ${macroName(p.name)}(hc_value) { ${
            if (credit(p).isEmpty) s"hc::receive<${p.width / 32}>(${p.name}, hc_value);"
            else s"bool hc_last = hc::receive_element<${p.width / 32}>(${p.name}, hc_value); if (hc_last) { ${credit(p)} }"} }
           |
           |// ${p.name}: loop over a whole burst of hc_count elements, faster than reading them one by one.
           |// ${burstName(p.name)}(x, n) { use x; }   Do not leave the loop early.
           |#define ${burstName(p.name)}(hc_value, hc_count) ${burstLoop(p)}""".stripMargin
      else
        s"""// ${p.name}: ${p.width} bits.
           |#define ${macroName(p.name)}(hc_value) { hc::receive<${p.width / 32}>(${p.name}, hc_value); ${credit(p)} }""".stripMargin

    private def outputMacro(s: OutStream, p: OutPort): String = {
      val name = macroName(p.name)
      p.name match {
        case Rw("read", "Single", w, _) => s"// ${p.name}: request the $w-bit value at a byte address.\n#define $name(hc_addr) { ${send(s, p, "hc::address(hc_addr)")} }"
        case Rw("read", "Stream", w, _) => s"// ${p.name}: request count $w-bit elements from a byte address. count must not be 0.\n#define $name(hc_addr, hc_count) { ${send(s, p, "hc::burst(hc_addr, hc_count)")} }"
        case Rw("write", _, w, _)       => s"// ${p.name}: write a $w-bit value to a byte address.\n#define $name(hc_addr, hc_data) { ${send(s, p, s"hc::write_request<${p.width / 32}>(hc_addr, hc_data)")} }"
        case _                          => s"// ${p.name}: ${p.width} bits.\n#define $name(hc_value) { ${send(s, p, "hc_value")} }"
      }
    }

    private def describe(s: OutStream): String = {
      val credits = plan.creditTags(e, s)
      val tags = if (!plan.isTagged(e, s)) Vector("untagged") else
        s.ports.zipWithIndex.map { case (p, i) => s"tag $i ${p.name}" } ++ credits.map { case (port, i) => s"tag $i credit for $port" }
      s"//   ${s.name}: ${if (isPacket(s)) "shared PLIO (packets)" else "own PLIO"}; ${tags.mkString(", ")}"
    }

    private val ports = outputs.flatMap(_.ports).map(_.name)

    def portsHeader: String = {
      val aliases = outputs.filter(_.name.contains("_spawnNext")).map(s =>
        s"// Also accept the spelling used by older kernels.\n#define ${s.name.replace("_spawnNext", "_SpawnNext")} ${s.name}")
      val macros =
        (if (e.hasPredecessor) Vector("// taskIn: record from the previous kernel of the chain.\n#define TASKIN(hc_value) { hc::receive<sizeof(hc_value) / 4>(taskIn, hc_value); }") else Vector.empty) ++
          (if (e.hasSuccessor) Vector("// forwardOut: record to the next kernel of the chain.\n#define FORWARD(hc_value) { hc::send<-1, 0, sizeof(hc_value) / 4>(forwardOut, hc_value); }") else Vector.empty) ++
          inputs.map(inputMacro) ++ (for (s <- outputs; p <- s.ports) yield outputMacro(s, p))
      s"""// Generated by HardCilk for kernel '$name'. Do not edit: it is rewritten with the
         |// project. Include it after the task structs (hc_types.h).
         |//
         |// Outputs:
         |${outputs.map(describe).mkString("\n")}
         |#pragma once
         |#include "hc_stream.h"
         |
         |// The kernel's signature with the stream types of this configuration. Use it as
         |// `HC_KERNEL_$name { ... }`, or write the same signature by hand.
         |#define HC_KERNEL_$name $prototype
         |$packetAlias
         |${(records ++ aliases ++ macros).mkString("\n\n")}
         |""".stripMargin
    }

    /** Lets a hand-written signature keep `output_stream_uint32 *` when sharing turns
      * the outputs into packet streams. Impossible if only some of them are.
      */
    private def packetAlias: String =
      if (outputs.exists(isPacket) && outputs.forall(isPacket) && !e.hasSuccessor)
        "// All outputs share PLIOs and are packet streams, whatever the signature says.\n#define output_stream_uint32 output_pktstream\n"
      else ""

    /** Structs whose layout HardCilk fixes (Util.WriteBundle). */
    private def records: Vector[String] = {
      def bundle(name: String, dataType: String, dataWidth: Int, allows: Int, width: Int): String = {
        val padding = (width - view.widthAddress - dataWidth - 32 - 32 * allows) / 32
        val allowFields = (0 until allows).map(i => s"  uint32_t allow${if (i == 0) "" else s"_$i"};").mkString("\n")
        s"""struct $name {
           |  uint64_t addr;
           |  $dataType;
           |  uint32_t size;   // log2 of the bytes to write
           |$allowFields${if (allows > 0) "\n" else ""}${if (padding > 0) s"  uint32_t _padding[$padding];\n" else ""}};
           |static_assert(sizeof($name) == ${width / 8}, "$name must be $width bits");""".stripMargin
      }
      val argument = Option.when(ports.contains("argDataOut")) {
        val bits = task.argumentSizeList.head
        val (name, field) = bits match {
          case 32 | 64 => (s"uint${bits}_t_arg_out", s"uint${bits}_t data")
          case _       => (s"arg${bits}_arg_out", s"uint32_t data[${bits / 32}]")
        }
        "// Write one argument, then release `allow` ARGOUTs.\n" + bundle(name, field, bits, 1, view.argDataOutBundleWidth(task))
      }
      val next = Option.when(ports.contains("spawnNext"))(view.spawnNextList.getOrElse(task.name, Nil)).toVector.flatten.map { target =>
        val width = view.taskDescriptors.find(_.name == target).get.widthTask
        val allows = if (task.variableSpawn) 0 else view.spawnList.getOrElse(task.name, Nil).size
        (if (allows > 0) "// Write a closure, then release `allow` TASKOUTs.\n"
         else "// Write a closure, then release TASKOUTs up to an all-zero record. Send one after the\n// last child of every spawned task type (variableSpawn).\n") +
          bundle(s"${target}_spawn_next", s"${target}_task data", width, allows, view.spawnNextBundleWidth(task))
      }
      (argument ++ next).toVector
    }

    def sourceTemplate: String = {
      def has(port: String) = ports.contains(port)
      val hints = Vector(
        inputs.filter(_.name != "taskIn").map(p => s"${macroName(p.name)}(x)${if (p.streamMode) "   // once per element" else ""}"),
        outputs.flatMap(_.ports).filter(_.isRw).map(p => s"${macroName(p.name)}(...)"),
        if (e.hasSuccessor) Vector("FORWARD(args)") else Vector.empty,
        // A write must be sent before the tokens it releases (see hc_stream.h).
        if (has("spawnNext")) Vector("SPAWNNEXT(next)   // before the TASKOUTs it releases, if there are many") else Vector.empty,
        ports.filter(_.startsWith("taskOut")).map(p => s"${macroName(p)}(child)"),
        if (has("argDataOut")) Vector("ARGDATAOUT(result)") else Vector.empty,
        if (has("argOut")) Vector("ARGOUT(args._cont)") else Vector.empty
      ).flatten
      s"""#include <adf.h>
         |#include "$name.h"
         |
         |// $prototype
         |HC_KERNEL_$name {
         |  ${e.task}_task args;
         |  TASKIN(args)
         |
         |  // Available here:
         |${hints.map(h => s"  //   $h").mkString("\n")}
         |}
         |""".stripMargin
    }
  }

  private def typesTemplate(view: FullSysGenDescriptor): String = {
    val structs = view.taskDescriptors.map { task =>
      val words = task.widthTask / 32
      val head =
        if (task.isCont) s"  uint32_t _counter;   // arguments still missing\n  uint32_t arg0;\n  uint64_t _cont;\n"
        else s"  uint64_t _cont;\n"
      val rest = words - (if (task.isCont) 4 else 2)
      s"""struct ${task.name}_task {
         |$head${if (rest > 0) s"  uint32_t args[$rest];\n" else ""}};
         |static_assert(sizeof(${task.name}_task) == ${task.widthTask / 8}, "${task.name} tasks are ${task.widthTask} bits");
         |""".stripMargin
    }
    s"""// Task layouts. Replace the args fields with your own; keep each size.
       |#pragma once
       |#include <cstddef>
       |#include <cstdint>
       |
       |${structs.mkString("\n")}""".stripMargin
  }

  private val streamLibrary: String =
    """// HardCilk stream library for AIE kernels. Generated; do not edit.
      |//
      |// Kernels use the macros of <kernel>_ports.h. Each macro moves one whole record.
      |//
      |// Order of outputs: SPAWNNEXT and ARGDATAOUT write memory and then release
      |// TASKOUTs and ARGOUTs, which wait in the PL (8 per kernel) until released. A
      |// kernel that sends more than 8 of them must send the write first.
      |#pragma once
      |#include <adf.h>
      |#include <cstdint>
      |
      |/** An address from the PL, for example a closure from CLOSUREIN. */
      |struct hs_addr {
      |  uint64_t data;
      |};
      |
      |namespace hc {
      |
      |template <unsigned Words> struct words_t {
      |  uint32_t word[Words];
      |};
      |
      |inline hs_addr address(uint64_t a) {
      |  hs_addr r;
      |  r.data = a;
      |  return r;
      |}
      |
      |inline words_t<4> burst(uint64_t a, uint32_t count) {
      |  words_t<4> r;
      |  r.word[0] = uint32_t(a);
      |  r.word[1] = uint32_t(a >> 32);
      |  r.word[2] = count;
      |  r.word[3] = 0;
      |  return r;
      |}
      |
      |/** View of a value as stream words, low word first. */
      |template <class T> union bits_of {
      |  static_assert(sizeof(T) % 4 == 0, "stream values must be whole 32-bit words");
      |  T value;
      |  uint32_t word[sizeof(T) / 4];
      |  bits_of() {}
      |};
      |
      |template <unsigned Words, class T> inline words_t<Words> write_request(uint64_t a, const T &data) {
      |  static_assert(sizeof(T) / 4 + 2 <= Words, "value is wider than the write port");
      |  bits_of<T> b;
      |  b.value = data;
      |  words_t<Words> r;
      |  r.word[0] = uint32_t(a);
      |  r.word[1] = uint32_t(a >> 32);
      |  for (unsigned i = 2; i < Words; ++i) r.word[i] = i - 2 < sizeof(T) / 4 ? b.word[i - 2] : 0;
      |  return r;
      |}
      |
      |#ifdef __ADF_FRONTEND__
      |// The graph compiler only needs kernel prototypes.
      |template <unsigned Words, class T> void receive(input_stream_uint32 *, T &);
      |template <unsigned Words, class T> bool receive_element(input_stream_uint32 *, T &);
      |template <int Tag, unsigned TagWords, unsigned Words, class S, class T> void send(S *, const T &);
      |template <int Tag, unsigned TagWords, class S> void send_credit(S *);
      |#else
      |
      |/** Keeps accesses to different streams in program order. */
      |inline void fence() {
      |#ifdef __chess__
      |  chess_separator_scheduler(1);
      |#endif
      |}
      |
      |// Only shared outputs need fences: their packets must not mix, and a credit must follow the read
      |// that frees the slot. Fences elsewhere would keep the compiler from pipelining loops.
      |inline void fence_for(output_stream_uint32 *) {}
      |inline void fence_for(output_pktstream *) { fence(); }
      |
      |// A shared PLIO carries packets: header, record, TLAST.
      |inline void open(output_stream_uint32 *) {}
      |inline void open(output_pktstream *out) { writeHeader(out, 0, getPacketid(out, 0)); }
      |
      |template <unsigned I, unsigned N> struct each_word {
      |  template <class S> static inline __attribute__((always_inline)) void write(S *out, const uint32_t *w, bool ends) {
      |    ::writeincr(out, w[I], ends && I + 1 == N);
      |    each_word<I + 1, N>::write(out, w, ends);
      |  }
      |  static inline __attribute__((always_inline)) void read(input_stream_uint32 *in, uint32_t *w) {
      |    w[I] = ::readincr(in);
      |    each_word<I + 1, N>::read(in, w);
      |  }
      |};
      |template <unsigned N> struct each_word<N, N> {
      |  template <class S> static inline void write(S *, const uint32_t *, bool) {}
      |  static inline void read(input_stream_uint32 *, uint32_t *) {}
      |};
      |
      |template <class S> inline void zeros(S *out, unsigned n, bool ends) {
      |  for (unsigned i = 0; i < n; ++i) ::writeincr(out, uint32_t(0), ends && i + 1 == n);
      |}
      |
      |/** Receives one record of Words words. */
      |template <unsigned Words, class T> inline void receive(input_stream_uint32 *in, T &value) {
      |  static_assert(sizeof(T) == Words * 4, "value does not have the width of this port");
      |  bits_of<T> b;
      |  each_word<0, Words>::read(in, b.word);
      |  value = b.value;
      |}
      |
      |/** Receives one element of a burst. True when it ends a packet, and so a receive slot. */
      |template <unsigned Words, class T> inline bool receive_element(input_stream_uint32 *in, T &value) {
      |  static_assert(sizeof(T) == Words * 4, "value does not have the width of this port");
      |  bits_of<T> b;
      |  each_word<0, Words - 1>::read(in, b.word);
      |  bool last;
      |  b.word[Words - 1] = ::readincr(in, last);
      |  value = b.value;
      |  fence();
      |  return last;
      |}
      |
      |/** Sends one record. Tag >= 0 selects the logical output of a tagged stream: a
      |  * tag of TagWords words comes first and the payload fills whole units of
      |  * TagWords words.
      |  */
      |template <int Tag, unsigned TagWords, unsigned Words, class S, class T> inline void send(S *out, const T &value) {
      |  static_assert(sizeof(T) == Words * 4, "value does not have the width of this port");
      |  constexpr unsigned padding = TagWords ? (TagWords - Words % TagWords) % TagWords : 0;
      |  bits_of<T> b;
      |  b.value = value;
      |  fence_for(out);
      |  open(out);
      |  if (Tag >= 0) {
      |    ::writeincr(out, uint32_t(Tag), false);
      |    zeros(out, TagWords - 1, false);
      |  }
      |  each_word<0, Words>::write(out, b.word, padding == 0);
      |  if (padding) zeros(out, padding, true);
      |  fence_for(out);
      |}
      |
      |/** Tells the PL that a receive slot is free again: a tag without payload. */
      |template <int Tag, unsigned TagWords, class S> inline void send_credit(S *out) {
      |  fence();
      |  open(out);
      |  ::writeincr(out, uint32_t(Tag), TagWords == 1);
      |  if (TagWords > 1) zeros(out, TagWords - 1, true);
      |  fence();
      |}
      |#endif
      |
      |} // namespace hc
      |""".stripMargin
}
