#include "spmv_readvalues.h"
HC_KERNEL_spmv_readvalues {
  spmv_row_task t;
  TASKIN(t)
  FORWARD(t)
  if (t.count) { READSTREAMOUT(t.values + uint64_t(t.begin) * 4, t.count) }
  uint32_t column;
  READSTREAMBURST(column, t.count) FORWARD(column)
}
