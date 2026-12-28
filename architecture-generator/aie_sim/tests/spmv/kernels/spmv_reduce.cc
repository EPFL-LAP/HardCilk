#include "spmv_reduce.h"
HC_KERNEL_spmv_reduce {
  spmv_row_task t;
  TASKIN(t)
  float sum = 0;
  for (uint32_t i = 0; i < t.count; ++i) {
    float a, x;
    TASKIN(a)
    READSINGLEIN(x)
    sum += a * x;
  }
  uint32_t_arg_out result;
  union { float f; uint32_t u; } bits;
  bits.f = sum;
  result.addr = t.y + uint64_t(t.row) * 4;
  result.data = bits.u;
  result.size = 2;
  result.allow = 1;
  ARGDATAOUT(result)
  ARGOUT(t._cont)
}
