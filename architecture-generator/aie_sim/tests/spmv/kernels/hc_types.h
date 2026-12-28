#pragma once
#include <cstddef>
#include <cstdint>

struct spmv_row_task {
  uint64_t row_offsets, columns, values, x, y;  // byte addresses
  uint64_t _cont;
  uint32_t row, rows, begin, count;
};
typedef spmv_row_task spmv_dispatch_task;
static_assert(sizeof(spmv_row_task) == 64, "spmv tasks are 512 bits");
