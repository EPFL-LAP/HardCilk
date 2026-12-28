#include "spmv_readvalues.h"
HC_KERNEL_spmv_readvalues {
  spmv_row_task t;
  TASKIN(t)
  FORWARD(t)
  if (t.count) { READSTREAMOUT(t.values + uint64_t(t.begin) * 4, t.count) }
  for (uint32_t i = 0; i < t.count; ++i) {
    uint32_t column;
    READSTREAMIN(column)
    FORWARD(column)
  }
}
