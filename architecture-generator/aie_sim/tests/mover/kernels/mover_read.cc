#include "mover_read.h"
HC_KERNEL_mover_read {
  mover_task t;
  TASKIN(t)
  FORWARD(t)
  READSTREAMOUT(t.from, t.blocks)
}
