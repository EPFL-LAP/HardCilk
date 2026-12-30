#include "spmv_gather.h"
HC_KERNEL_spmv_gather {
  spmv_row_task t;
  TASKIN(t)
  FORWARD(t)
  float value;
  READSTREAMBURST(value, t.count) {
    uint32_t column;
    TASKIN(column)
    READSINGLEOUT(t.x + uint64_t(column) * 4)
    FORWARD(value)
  }
}
