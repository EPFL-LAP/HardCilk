# V10 input and output PLIO sharing

V10 is a complete separate copy of V9-InOut. Existing V9 files were not edited.
Copied historical builds are **not V10 builds**: use the new `v10_*` build names below.

## What changed

The output converter installs `verification/aie-output/packet_writer_v10.h`.
It buffers a fixed-width record in the C++ implementation, emits the header and
unrolled payload, caches the packet ID, and forces the small serialization helpers
to inline. Constant padding writes are explicit and credit loops are unrolled.
The AIE compiler can eliminate the buffer and schedule the stream operations.
This removes the expensive per-word counter/branch path and helper calls measured
in the existing triangle diagnosis. It adds no adapter AIE kernels.

The V9 input arbitration, after-consumption credits, packet layouts and both PL
demultiplexers retain their protocols. The output packet header, data/credit tags,
padding, payload order and TLAST remain compatible with V9. This change does not
reduce credit traffic or eliminate physical sharing bandwidth limits.

The supervisor SpMV template and its host are copied into
`examples/supervisor-spmv-native`. `examples/supervisor-spmv` contains the same
arithmetic with the existing supervisor integration's input-credit calls. Its
helper conversion and source validation are integrated into the V10 build script.
The supervisor integration's memory allocation fix is included in
`HBMInterconnect.scala`: when memory clients need multiplexing, reserve at least
one AXI port for scheduler/notifier traffic. This prevents starving that traffic
at high worker counts. It applies to both native and shared builds.

## Verified without full application or FPGA builds

- Generated graphs and source checks: triangle 16 workers (80 worker kernels),
  SpMV 32 workers (160 worker kernels), no output adapter kernels.
- Triangle pipeline: degrees 0/1/7/8/9/33/1024/1025, including chunk boundaries;
  data, credits, headers, padding, TLAST and computed counts match the V9 writer.
- SpMV: row lengths 0/1/7/8/9/200/257; FP32 results and serialized data match the
  supervisor kernels; credit counts and packet framing pass.
- Writer record boundaries: widths 1/2/3/4/6/8/16/32/36, repeated records,
  incomplete-record buffering, packet-ID caching and TLAST pass.
- Actual AIE compiler and simulator probes, with switch verification enabled:

| Probe packet | V9 header to TLAST | V10 header to TLAST |
|---|---:|---:|
| 4-word request | 38.4 ns | 12.8 ns |
| 8-word tagged request | 83.2 ns | 25.6 ns |
| 8-word credit | 80.0 ns | 25.6 ns |
| 6-word tagged request | 41.6 ns | 19.2 ns |
| 6-word credit | 51.2 ns | 19.2 ns |

Every V10 probe beat is spaced 3.2 ns apart on the probe's 32-bit PLIO.
All values and TLAST flags match. These are controlled one-kernel probes, not
full application throughput or physical timing measurements. Details and VCDs:
`verification/v10/compiler-probes`; machine-readable results:
`verification/v10/packet-probe-results.json`.

The build checks compiled AIE object listings for calls to the generic packet
writer and fails before RTL generation if those calls remain. Existing mapping,
input scheduling, FIFO routing and switch verification checks remain enabled.

## Comparison configurations

| Variant | Workers | Sharing per worker endpoint | Large virtual queue |
|---|---:|---|---:|
| triangle_native8 | 8 | none | vertex_map: 4,194,304 |
| triangle_shared16_f2 | 16 | 8 groups × 2, all 5 inputs and 6 outputs | vertex_map: 4,194,304 |
| spmv_native16 | 16 | none | spmv_row: 1,048,576 |
| spmv_shared32_f2 | 32 | 16 groups × 2, all 5 inputs and 6 outputs | spmv_row: 1,048,576 |

Singleton control kernels remain unshared. Triangle other virtual queues are
1024. SpMV dispatcher scheduler is 65536 and its notifier is 1024.
Descriptors: `run-descriptors/v10/<variant>.json`. Frequencies are 300 MHz.
Within each pair, application data, queue sizes and runtime arguments match.

## Physical build commands

Run on the server. These commands build only; they do not load or reset the card.
None has been executed as part of V10 preparation.

```bash
cd /home/firoozi/repos/HardCilk-PLIOSharingV10-InOut

tmux new-session -d -s v10_tc_native8 \
  'bash /home/firoozi/repos/HardCilk-PLIOSharingV10-InOut/scripts/build_v10_comparison.sh triangle_native8'

tmux new-session -d -s v10_tc_shared16 \
  'bash /home/firoozi/repos/HardCilk-PLIOSharingV10-InOut/scripts/build_v10_comparison.sh triangle_shared16_f2'

tmux new-session -d -s v10_spmv_native16 \
  'bash /home/firoozi/repos/HardCilk-PLIOSharingV10-InOut/scripts/build_v10_comparison.sh spmv_native16'

tmux new-session -d -s v10_spmv_shared32 \
  'bash /home/firoozi/repos/HardCilk-PLIOSharingV10-InOut/scripts/build_v10_comparison.sh spmv_shared32_f2'
```

Start at most two concurrently to limit Vivado resource contention. Logs and
exit-status files are in `v10-build-logs`. Follow, for example:

```bash
tail -F /home/firoozi/repos/HardCilk-PLIOSharingV10-InOut/v10-build-logs/v10_spmv_shared32_f2_hw.log
```

If a build name already exists, choose another explicitly; the script never
overwrites it by default:

```bash
bash scripts/build_v10_comparison.sh spmv_shared32_f2 v10_spmv_shared32_f2_hw_retry1
```

## Measure after the builds finish

Use the same card, graph or synthetic input, clock and reset procedure. Run each
pair alternately at least three times and collect application execution time and
correctness. Do not reset a card that another user is using.

SpMV command inside either completed SpMV project:

```bash
source /opt/xilinx/xrt/setup.sh
unset XCL_EMULATION_MODE
cd /home/firoozi/repos/HardCilk-PLIOSharingV10-InOut/builds/v10_spmv_shared32_f2_hw
./src/host/build-hw/projects/pageRank/spmv_xrt \
  xclbins/spmv_hw.xclbin --synthetic 1000000 1000 200 1
```

For native SpMV change the project to `v10_spmv_native16_hw`.

Triangle command inside either completed triangle project:

```bash
cd /home/firoozi/repos/HardCilk-PLIOSharingV10-InOut/builds/v10_triangle_shared16_f2_hw
./src/host/build-hw/projects/triangleCount/triangleCount_xrt \
  xclbins/triangleCount_hw.xclbin /tools/graphs/com-orkut.ungraph.txt
```

For native triangle change the project to `v10_triangle_native8_hw`.
These are host commands only; perform the normal card reset beforehand after
confirming it is free. They must not overlap on the same card.

The performance target is `native_time / shared_time > 1.5`, or
`shared_time < native_time / 1.5`: more than 50% greater throughput means more than
33.3% less execution time. This target remains unverified. Shared bandwidth,
credit traffic, DDR throughput and scheduling can still limit scaling after
writer overhead is removed. A completed FPGA build must also be checked for
timing closure before interpreting its measured results.

## Complete-record output revision

The current SpMV and triangle preparation emits complete packets without mutable
per-word writer state. Supervisor arithmetic, memory requests, input credits and
PL framing are preserved. See [validation and build/run commands](verification/v10/RECORD-OUTPUTS.md).
Use fresh `*_records_hw` project names to distinguish this revision from the
previously measured V10 images. Physical speedup is not yet measured.
