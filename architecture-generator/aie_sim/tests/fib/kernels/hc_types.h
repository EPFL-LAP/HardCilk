#pragma once
#include <cstddef>
#include <cstdint>

struct fib_task {
  uint64_t _cont;
  uint32_t n;
  uint32_t _padding[5];
};
static_assert(sizeof(fib_task) == 32, "fib tasks are 256 bits");

struct fib_cont0_task {
  uint32_t _counter;
  uint32_t f1;
  uint64_t _cont;
  uint32_t f2;
  uint32_t _padding[3];
};
static_assert(sizeof(fib_cont0_task) == 32, "fib_cont0 tasks are 256 bits");
