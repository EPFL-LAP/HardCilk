// y = A x for a random CSR matrix on the simulated system.
#include "hardCilkDriver.h"
#include "simulator.h"
#include <cstdio>
#include <random>

struct Task { uint64_t row_offsets, columns, values, x, y, cont; uint32_t row, rows, begin, count; };

struct Spmv : hardCilkDriver {
  using hardCilkDriver::hardCilkDriver;
  uint32_t rows = 100, cols = 300, seed = 1;
  template <class T> uint64_t upload(const std::vector<T> &v) {
    uint64_t a = memory_->allocateMemFPGA(v.size() * sizeof(T), 512);
    memory_->copyToDevice(a, reinterpret_cast<const uint8_t *>(v.data()), v.size() * sizeof(T));
    return a;
  }
  int run_test_bench() override {
    std::mt19937 rng(seed);
    std::vector<uint32_t> offsets{0}, columns;
    std::vector<float> values, x(cols), y(rows, -1e9f), expected(rows);
    for (auto &v : x) v = float(int(rng() % 17) - 8);
    for (uint32_t r = 0; r < rows; ++r) {
      // Empty, short and long rows, so bursts are cut at every length.
      uint32_t n = rng() % 5 == 0 ? 0 : rng() % 7 == 0 ? 60 + rng() % 90 : rng() % 20;
      for (uint32_t i = 0; i < n; ++i) {
        columns.push_back(rng() % cols);
        values.push_back(float(int(rng() % 31) - 15));
        expected[r] += values.back() * x[columns.back()];
      }
      offsets.push_back(columns.size());
    }
    Task t{};
    t.row_offsets = upload(offsets); t.columns = upload(columns); t.values = upload(values);
    t.x = upload(x); t.y = upload(y); t.rows = rows;
    std::vector<uint32_t> continuation(16, 0);
    continuation[0] = rows + 2;  // every row and the root notify once; stop at one
    t.cont = upload(continuation);
    initSystem(std::vector<Task>{t}, [](int32_t n) { return n == 1; });
    uint64_t start = sim::cycles();
    startSystem();
    managementLoop();
    printf("run phase: %lu cycles\n", (unsigned long)(sim::cycles() - start));
    memory_->copyFromDevice(reinterpret_cast<uint8_t *>(y.data()), t.y, rows * 4);
    int wrong = 0;
    for (uint32_t r = 0; r < rows; ++r)
      if (y[r] != expected[r] && ++wrong < 5) printf("row %u: %g, expected %g\n", r, y[r], expected[r]);
    printf("%u rows, %zu nonzeros, %d wrong, expected 0, %lu cycles\n", rows, values.size(), wrong, (unsigned long)sim::cycles());
    return wrong != 0;
  }
};

int main(int argc, char **argv) {
  auto options = sim::parseOptions(argc, argv);
  auto memory = sim::open(options);
  Spmv spmv(memory.get());
  spmv.seed = options.seed;
  for (int i = 1; i + 1 < argc; ++i) if (std::string(argv[i]) == "--rows") spmv.rows = atoi(argv[i + 1]);
  int status = spmv.run_test_bench();
  sim::finish();
  printf(status ? "TEST FAILED\n" : "TEST PASSED\n");
  return status;
}
