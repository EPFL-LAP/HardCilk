// Full-system simulation: AIE graph model + Verilated HardCilk + host driver.
#pragma once
#include "memIO.h"
#include <cstdint>
#include <memory>

namespace sim {
struct Options {
  uint64_t seed = 1;
  uint64_t maxCycles = 50000000;
  int busyPercent = 10;    // chance that a stream access is followed by a pause
  int memoryLatency = 60;  // PL cycles
};
/** Reads --seed, --max-cycles, --busy, --latency. */
Options parseOptions(int argc, char **argv);

/** The device as the HardCilk driver sees it. Register accesses advance time. */
std::shared_ptr<Memory> open(const Options &options);
uint64_t cycles();
/** Runs until AIE and memory are idle, checks for leftovers and prints statistics. */
void finish();
} // namespace sim
