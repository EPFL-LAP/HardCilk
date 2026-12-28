// Copies memory with 256-bit burst reads and 128-bit single writes.
#include "hardCilkDriver.h"
#include "simulator.h"
#include <algorithm>
#include <cstdio>
#include <random>

struct Task { uint64_t cont, from, to; uint32_t blocks, padding; };

struct Mover : hardCilkDriver {
  using hardCilkDriver::hardCilkDriver;
  int run_test_bench() override { return 0; }
};

int main(int argc, char **argv) {
  auto options = sim::parseOptions(argc, argv);
  auto memory = sim::open(options);
  Mover mover(memory.get());
  std::mt19937 rng(options.seed);
  const uint32_t tasks = 40, maxBlocks = 100;
  std::vector<uint32_t> data(tasks * maxBlocks * 8), copied(data.size());
  for (auto &v : data) v = rng();
  uint64_t from = memory->allocateMemFPGA(data.size() * 4, 4096), to = memory->allocateMemFPGA(data.size() * 4, 4096);
  uint64_t done = memory->allocateMemFPGA(32, 32);
  memory->copyToDevice(from, reinterpret_cast<uint8_t *>(data.data()), data.size() * 4);
  memory->copyToDevice(to, reinterpret_cast<uint8_t *>(copied.data()), copied.size() * 4);
  uint32_t counter[8] = {tasks + 1};
  memory->copyToDevice(done, reinterpret_cast<uint8_t *>(counter), 32);
  std::vector<Task> roots;
  std::vector<uint32_t> expected(data.size());
  for (uint32_t i = 0; i < tasks; ++i) {
    uint32_t blocks = 1 + rng() % maxBlocks, first = i * maxBlocks * 8;
    roots.push_back({done, from + first * 4, to + first * 4, blocks, 0});
    std::copy_n(data.begin() + first, blocks * 8, expected.begin() + first);
  }
  mover.initSystem(roots, [](int32_t n) { return n == 1; });
  mover.startSystem();
  mover.managementLoop();
  sim::finish();  // single writes are not acknowledged to the kernel
  memory->copyFromDevice(reinterpret_cast<uint8_t *>(copied.data()), to, copied.size() * 4);
  bool ok = copied == expected;
  printf(ok ? "TEST PASSED\n" : "TEST FAILED\n");
  return !ok;
}
