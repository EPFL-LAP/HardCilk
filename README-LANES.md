# AIE lanes, PLIO sharing and the kernel library

A HardCilk PE can contain several copies of its AIE pipeline. Each copy is a *lane*.
The scheduler, closure allocator and argument notifier networks see one PE, so more
AIE compute does not cost more of them.

## Descriptor

```json
"taskDescriptors": [{
  "name": "spmv_row",
  "numProcessingElements": 24,
  "duplicate": 2,
  "mergedOutputs": [["taskOut", "argDataOut"], ["argOut", "spawnNext"]]
}],
"subPEList": {
  "spmv_gather": { "peName": "spmv_row",
    "rwRequest": { "type": "read", "mode": "single", "portWidth": 32, "nextsubPE": "spmv_reduce", "shared": true } }
},
"plioSharing": [
  { "ports": ["spmv_readrows.taskIn"], "lanes": 4 },
  { "ports": ["spmv_reduce.argOut", "spmv_reduce.argDataOut"], "lanes": 2 }
]
```

| Field | Meaning |
|---|---|
| `duplicate` | Lanes per PE. Default 1. The task must be stateless: any lane may get any task. |
| `rwRequest.shared` | One read/write engine per PE for all its lanes, instead of one per lane. Default `false`. |
| `mergedOutputs` | Logical outputs that share one kernel output port, as tagged records. |
| `plioSharing` | One entry per *type* of shared PLIO. It applies to every PE of the task. |

`plioSharing` entries:

| Field | Meaning |
|---|---|
| `ports` | `subPE.port`, or `task.port` without sub-PEs. Several ports share the PLIO: inputs of one task, or outputs of one kernel. |
| `lanes` | Lanes on one PLIO, counted across PEs. It must divide PEs x `duplicate`, and `lanes` and `duplicate` must divide each other. 1 means no sharing between lanes. |
| `creditReturnPort` | Kernel output that returns the input's credits. Default: the memory request port, else `argOut`. |
| `fifoWords`, `segmentBeats` | Receive FIFO depth and read-stream packet length. Derived when absent. |

A port without an entry uses `lanes = duplicate`. All AXI traffic of a PE's lanes uses
the PE's masters, whatever `shared` says.

Older descriptors keep working: `aiePlioSharingGroups` (V11) is unchanged but cannot be
mixed with `duplicate` or `plioSharing`, and a descriptor with none of these generates
the same hardware as before.

### Limits

- **Input PLIOs: keep lanes x ports at 4 or below.** An AIE switch port has four packet
  match slots, and aiecompiler 2022.2 often fails above that (error 77-4394). The
  generator warns.
- Receive FIFOs of one PLIO need distinct depths below 40 words. A 512-bit task needs 16.
- Packet IDs allow 32 streams per PLIO.
- Outputs of different kernels cannot share a PLIO: a later kernel's credits may be what
  drains an earlier kernel's requests.
- One AXI master carries all reads of a PE. Memory-bound tasks gain less from
  `duplicate` than from more PEs.
- No multi-FPGA support, and HLS PEs cannot be duplicated.

## Kernels

`-k` writes two folders under `src/aie/`:

- `hardcilk/` belongs to the generator. `<kernel>_ports.h` defines one macro per port, and
  its header comment shows how each stream reaches the PL.
- `kernel_templates/` holds starting points. Copy them to `kernels/` (and `kernels.h` to
  `src/aie/`), then fill in the task structs in `hc_types.h`.

| Macro | Port |
|---|---|
| `TASKIN(x)`, `CLOSUREIN(x)`, ... | receive one record; returns the credit if the PLIO is shared |
| `TASKOUT(x)`, `TASKOUTGLOBAL(x)`, `ARGOUT(x)` | send one record |
| `ARGDATAOUT(x)`, `SPAWNNEXT(x)` | write memory, then release `allow` ARGOUTs or TASKOUTs |
| `READSINGLEOUT(addr)`, `READSINGLEIN(x)` | read one value |
| `READSTREAMOUT(addr, count)`, `READSTREAMIN(x)` | read a burst, one element per call |
| `READSTREAMBURST(x, count) { use x; }` | loop over a whole burst; faster, because it does not read TLAST. Do not leave the loop early. To store the elements, index an array (`a[i] = x; ++i;`): advancing a pointer prevents pipelining. A burst can be taken in several loops if all but the last read a multiple of `segmentBeats` elements (default 256 bits) |
| `WRITESINGLEOUT(addr, data)` | write one value |
| `FORWARD(x)` | send to the next kernel of the chain, which uses `TASKIN` |

Kernels do not change when sharing changes. Shared outputs are `output_pktstream *`
instead of `output_stream_uint32 *`; the header hides that when it holds for all outputs
of a kernel. If only some are shared, write the signature as `HC_KERNEL_<name> { ... }`.

Released TASKOUTs and ARGOUTs wait in an 8-entry buffer. A kernel that sends more than 8
for one write must send the SPAWNNEXT or ARGDATAOUT first.

## Simulation

`architecture-generator/aie_sim` runs a generated project natively: `project.h` and the
kernels compile against a model of ADF, and the RTL runs in Verilator under the normal
HardCilk driver. It needs no Xilinx tools.

    cd architecture-generator/aie_sim
    ./run_tests.py            # all configurations, about 90 s with HARDCILK_CLASSPATH set
    ./build.py DESCRIPTOR KERNEL_DIR MAIN.cpp OUT && OUT/simulate --seed 1

`prepare_hw.py` assembles a VCK5000 project from the same inputs, and `xrt/simulator.h`
lets the same test program run on the card.
Card memory keeps its contents between runs, so the program must initialise its result.

All kernels run in one process in the simulator. A `static` array in a kernel is therefore
shared by all PEs and lanes there, while every AIE tile has its own. Declare such arrays
inside the kernel function when `__AIENGINE__` is not defined.
