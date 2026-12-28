#include "mover_write.h"
HC_KERNEL_mover_write {
  mover_task t;
  TASKIN(t)
  for (uint32_t i = 0; i < t.blocks; ++i) {
    block32 b;
    READSTREAMIN(b)
    WRITESINGLEOUT(t.to + i * 32, b.half[0])
    WRITESINGLEOUT(t.to + i * 32 + 16, b.half[1])
  }
  ARGOUT(t._cont)
}
