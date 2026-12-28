#include "spmv_dispatch.h"
HC_KERNEL_spmv_dispatch {
  spmv_dispatch_task t;
  TASKIN(t)
  for (uint32_t row = 0; row < t.rows; ++row) {
    t.row = row;
    TASKOUTGLOBAL(t)
  }
  ARGOUT(t._cont)
}
