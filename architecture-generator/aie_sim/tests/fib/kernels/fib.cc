/* A simple kernel
 */
#include <adf.h>
#include "fib.h"

// inputs: taskin, closurein
// outputs: taskout, argdataout, argout, spawnnext

void fib(input_stream_uint32 * taskIn, output_stream_uint32 * taskOut_argDataOut, input_stream_uint32 * closureIn, output_stream_uint32 * argOut_SpawnNext) {
  uint32_t f1;
  uint32_t f2;
  fib_task args;
  TASKIN(args)
  if ((args.n < 2)) {
    ARGOUT(args._cont)
    uint32_t_arg_out result;
    result.addr = args._cont;
    result.data = args.n;
    result.size = 2;
    result.allow = 1;
    ARGDATAOUT(result)
  } else {
    uint32_t SN_fib_cont0c_cnt = 2;
    fib_cont0_task SN_fib_cont0c;
    SN_fib_cont0c._cont = args._cont;
    SN_fib_cont0c._counter = SN_fib_cont0c_cnt;
    hs_addr SN_fib_cont0c_k;
    CLOSUREIN(SN_fib_cont0c_k)

    fib_task fib_args0;
    fib_args0._cont = SN_fib_cont0c_k.data + offsetof(fib_cont0_task, f1);
    fib_args0.n = (args.n - 1);
    TASKOUT(fib_args0)

    fib_task fib_args1;
    fib_args1._cont = SN_fib_cont0c_k.data + offsetof(fib_cont0_task, f2);
    fib_args1.n = (args.n - 2);
    TASKOUT(fib_args1)

    fib_cont0_spawn_next SN_fib_cont0;
    SN_fib_cont0.addr = SN_fib_cont0c_k.data;
    SN_fib_cont0.data = SN_fib_cont0c;
    SN_fib_cont0.size = 5;
    SN_fib_cont0.allow = SN_fib_cont0c_cnt;
    SPAWNNEXT(SN_fib_cont0)
  }
}
