#include "spmv_readrows.h"
HC_KERNEL_spmv_readrows {
  spmv_row_task t;
  TASKIN(t)
  FORWARD(t)
  READSINGLEOUT(t.row_offsets + uint64_t(t.row) * 4)
  READSINGLEOUT(t.row_offsets + uint64_t(t.row) * 4 + 4)
}
