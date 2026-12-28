#pragma once
#include <cstddef>
#include <cstdint>

struct mover_task {
  uint64_t _cont, from, to;
  uint32_t blocks, padding;
};
static_assert(sizeof(mover_task) == 32, "mover tasks are 256 bits");
struct block16 { uint32_t word[4]; };
struct block32 { block16 half[2]; };
