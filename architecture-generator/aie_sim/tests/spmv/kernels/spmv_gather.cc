#include "spmv_gather.h"
HC_KERNEL_spmv_gather {
  spmv_row_task t;
  TASKIN(t)
  FORWARD(t)
  for (uint32_t i = 0; i < t.count; ++i) {
    uint32_t column;
    float value;
    TASKIN(column)
    READSTREAMIN(value)
    READSINGLEOUT(t.x + uint64_t(column) * 4)
    FORWARD(value)
  }
}
