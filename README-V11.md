# V11 input and output PLIO sharing

V11 is a complete copy of V10, including its existing examples and historical
build artifacts. New work is confined to this repository. Copied old build
artifacts are historical V9/V10 builds, not evidence of new V11 hardware builds.

## Changes

- Input descriptor validation and fixed-record/stream mux configuration accept
  every integer fan-in from **2 through 32**, including 3 and 5.
- The round-robin chooser wraps at the last actual lane, rather than at the
  largest value of its binary selector. The choice sequence for powers of two
  is unchanged.
- V10 complete-record output emission and the PL header-removing demultiplexer
  are retained. No extra AIE adapter kernels are introduced.
- Credit admission, after-consumption returns, bounded stream segments,
  per-destination FIFOs, packet IDs and the two PL splitting stages are retained.
- Supervisor SpMV arithmetic, accumulation order, decomposition, memory requests,
  task widths, queues and synthetic dataset are unchanged.

## Limits

Packet routing IDs have five bits: **32 lanes maximum**. That is a protocol
limit, not a guarantee that any complete graph will route or fit the FPGA.

The inherited exclusive receive-FIFO scheme uses depth `base + lane`, and every
branch must stay below 40 words. The base must hold a whole receive unit.
Thus a group requires `unitWords <= base <= 40 - fanIn`:

| Receive unit | Maximum input fan-in using this FIFO scheme |
|---|---:|
| 512-bit task (16 words) | 24 |
| 1024-bit task (32 words) | 8 |
| 8-word stream segment | 32 |

Output groups support 2..32 independently of that input FIFO limit.
Other AIE tiles, PLIOs, switch FIFOs, PL resources and timing can impose tighter
limits. For supervisor SpMV, five AIE kernels per worker plus the dispatcher
impose an absolute tile-count upper bound of 79 workers on a 400-tile device.
75/fan-in-5 fits that count; physical routing remains a build gate.

`make_v11_spmv_descriptor.py` preserves V10 FIFO depths for fan-ins 2..8.
For larger fan-ins it reduces the base only as necessary to keep the exclusive
branch depths below 40, rejecting any group that cannot hold a complete unit.
It rejects nondivisible worker counts, so every endpoint is shared uniformly.

## Prepared physical configurations

| Descriptor under `run-descriptors/v11/` | Workers | Per endpoint groups | AIE kernels |
|---|---:|---:|---:|
| `spmv_shared32_f2.json` | 32 | 16 x 2 | 161 |
| `spmv_shared48_f2.json` | 48 | 24 x 2 | 241 |
| `spmv_shared48_f3.json` | 48 | 16 x 3 | 241 |
| `spmv_shared64_f4.json` | 64 | 16 x 4 | 321 |
| `spmv_shared75_f5.json` | 75 | 15 x 5 | 376 |

Each shares all five worker input endpoint types and all six worker output
endpoint types. The single dispatcher remains the supervisor's dispatcher.
Row queues remain 1,048,576 per server; dispatch queues 65,536 and notifier 1,024.

## Build commands (build only)

Run from the server:

```bash
r=/home/firoozi/repos/HardCilk-PLIOSharingV11-InOut
for variant in spmv_shared48_f3 spmv_shared64_f4 spmv_shared75_f5; do
  tmux new-session -d -s "v11_${variant}_build" \
    "bash '$r/scripts/build_v11_comparison.sh' '$variant'"
done
```

Each new build uses a separate generator snapshot under `v11-generator-work/`,
so concurrent sbt processes have distinct startup sockets and compiler state.

Each build writes `v11-build-logs/v11_${variant}_records_hw.log` and a matching
`.exit-status`. No FPGA is reset or programmed during these builds.
To follow a build:

```bash
tail -n 100 -F /home/firoozi/repos/HardCilk-PLIOSharingV11-InOut/v11-build-logs/v11_spmv_shared48_f3_records_hw.log
```

To run a completed image (checks occupancy, then resets and runs when free):

```bash
bash /home/firoozi/repos/HardCilk-PLIOSharingV11-InOut/scripts/run_v11_record_fpga.sh \
  spmv v11_spmv_shared48_f3_records_hw
```

The dataset is exactly `--synthetic 1000000 1000 200 1`; use the corresponding
project name for fan-in 4 or 5. Execute physical runs sequentially.

Generate another full-sharing descriptor:

```bash
python3 scripts/make_v11_spmv_descriptor.py 60 5 run-descriptors/v11/spmv_shared60_f5.json
```

## Validation

`verification/v11/rtl-tests.log` records the production RTL tests. The harness
uses reversed packet IDs to check that routing does not assume ID equals lane.
Tests exercise repeated transfers on every lane, destination credit exhaustion,
continued service to other destinations, credit replenishment, periodic
backpressure, stable stalled output data, 4+3-word segmented streams,
TLAST, packet noninterleaving, and output header removal/record reconstruction.

Reproduce:

```bash
cd architecture-generator
sbt --server -batch 'Test / runMain aiehelpers.V11FanInEmit ../verification/v11/rtl'
cd ..
python3 verification/v11/run_rtl_tests.py --all
```

AIE-only compilation with switch verification, FIFO-route verification and
complete-record schedule verification is separate from FPGA synthesis:

```bash
HC_AIE_ONLY=1 HC_HOST_NAME=pageRank ./scripts/build_run_fpga.sh \
 run-descriptors/v11/spmv_shared48_f3.json examples/supervisor-spmv \
 v11_spmv48_f3_aie_check_again /dev/null
```

The checked-in application sources remain V10 copies. See
`verification/v11/v10-source-fingerprint.json` for the original source snapshot.

## Triangle descriptors

`triangle_shared15_f3.json` uses 15 workers, five groups of three per endpoint.
`triangle_shared20_f5.json` uses 20 workers, four groups of five per endpoint.
Both share all five worker input and six worker output endpoint types, preserve
V10 queues, and passed descriptor/AIE-project generation. They have not yet
been synthesized into physical FPGA images.

```bash
bash scripts/build_v11_comparison.sh triangle_shared20_f5
python3 scripts/make_v11_triangle_descriptor.py 30 3 run-descriptors/v11/triangle_shared30_f3.json
```

Validation outcomes are recorded in `verification/v11/VALIDATION.md`.
