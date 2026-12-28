// The simulator interface on a real card, so that one test program runs on both.
// The xclbin is named by the environment variable XCLBIN, the kernel by KERNEL.
#pragma once
#include "memIO_xrt.h"
#include <chrono>
#include <cstdlib>
#include <memory>

namespace sim {
struct Options { uint64_t seed = 1; };
inline Options parseOptions(int argc, char **argv) {
  Options o;
  for (int i = 1; i + 1 < argc; ++i) if (std::string(argv[i]) == "--seed") o.seed = strtoull(argv[i + 1], 0, 0);
  return o;
}
inline std::shared_ptr<Memory> open(const Options &) {
  static xrt::device device(0);
  auto uuid = device.load_xclbin(getenv("XCLBIN"));
  std::string kernel = getenv("KERNEL");
  static xrt::ip ip(device, uuid, kernel + ":{" + kernel + "_1}");
  return std::make_shared<XRTMemory>(device, ip);
}
/** Microseconds. */
inline uint64_t cycles() {
  return std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}
inline void finish() {}
} // namespace sim
