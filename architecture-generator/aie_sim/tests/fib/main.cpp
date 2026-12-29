// fib(n) on the simulated system.
#include "hardCilkDriver.h"
#include "simulator.h"
#include <cstdio>

struct Task { uint64_t cont; uint32_t n; uint32_t padding[5]; };
static bool written(int32_t v) { return v != 0; }

struct Fib : hardCilkDriver {
  using hardCilkDriver::hardCilkDriver;
  uint32_t n = 12;
  int run_test_bench() override {
    uint64_t closure = memory_->allocateMemFPGA(32, 32);
    const uint32_t cleared[8] = {};  // card memory keeps the last run's result, which would read as finished
    memory_->copyToDevice(closure, reinterpret_cast<const uint8_t *>(cleared), sizeof cleared);
    initSystem(std::vector<Task>{{closure + 4, n, {}}}, &written);
    uint64_t start = sim::cycles();
    startSystem();
    managementLoop();
    printf("run phase: %lu cycles\n", (unsigned long)(sim::cycles() - start));
    uint32_t result = 0;
    memory_->copyFromDevice(reinterpret_cast<uint8_t *>(&result), closure + 4, 4);
    uint32_t a = 0, b = 1;
    for (uint32_t i = 0; i < n; ++i) { uint32_t c = a + b; a = b; b = c; }
    printf("fib(%u) = %u, expected %u, %lu cycles\n", n, result, a, (unsigned long)sim::cycles());
    return result == a ? 0 : 1;
  }
};

int main(int argc, char **argv) {
  auto memory = sim::open(sim::parseOptions(argc, argv));
  Fib fib(memory.get());
  for (int i = 1; i + 1 < argc; ++i) if (std::string(argv[i]) == "--n") fib.n = atoi(argv[i + 1]);
  int status = fib.run_test_bench();
  sim::finish();
  printf(status ? "TEST FAILED\n" : "TEST PASSED\n");
  return status;
}
