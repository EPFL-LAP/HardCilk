#include <adf.h>
#include "fib_cont0.h"

HC_KERNEL_fib_cont0 {
  fib_cont0_task args;
  TASKIN(args)
  uint32_t_arg_out sum;
  sum.addr = args._cont;
  sum.data = args.f1 + args.f2;
  sum.size = 2;
  sum.allow = 1;
  ARGDATAOUT(sum)
  ARGOUT(args._cont)
}
