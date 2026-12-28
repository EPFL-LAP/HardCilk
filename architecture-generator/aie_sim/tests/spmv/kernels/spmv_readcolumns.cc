#include "spmv_readcolumns.h"
HC_KERNEL_spmv_readcolumns {
  spmv_row_task t;
  uint32_t end;
  TASKIN(t)
  READSINGLEIN(t.begin)
  READSINGLEIN(end)
  t.count = end - t.begin;
  FORWARD(t)
  if (t.count) { READSTREAMOUT(t.columns + uint64_t(t.begin) * 4, t.count) }
}
