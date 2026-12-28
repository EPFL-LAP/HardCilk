// Native model of the ADF graph classes and AIE1 stream intrinsics that HardCilk
// projects use. project.h and the kernels compile against it unchanged.
#pragma once
#include <cstdint>
#include <cstdlib>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <string>
#include <tuple>
#include <vector>

typedef unsigned int uint32;
typedef unsigned long long uint64;

namespace sim {
struct Word { uint32_t data; bool last; };
struct Channel {
  std::deque<Word> q;
  size_t capacity = 4;
  std::string name;
  uint64_t words = 0;                // consumed by a kernel
  bool full() const { return q.size() >= capacity; }
};
void yield();                       // give up this AIE step
void busy();                        // random compute delay
[[noreturn]] void fail(const std::string &message);
extern uint64_t progress;           // words moved by kernels, for the deadlock watchdog

struct Node {
  enum Kind { Kernel, PlioIn, PlioOut, Split, Merge } kind;
  std::string name;                 // PLIO name, or kernel function
  int bits = 0;                     // PLIO width
  std::vector<std::shared_ptr<Channel>> in, out;
  std::function<void(Node &)> run;  // kernels
};
extern std::vector<std::shared_ptr<Node>> nodes;
std::shared_ptr<Node> make(Node::Kind kind, const std::string &name);
inline std::shared_ptr<Channel> &slot(std::vector<std::shared_ptr<Channel>> &v, unsigned i) {
  if (v.size() <= i) v.resize(i + 1);
  return v[i];
}
// Packet ID of branch i of a split or merge; the generator reads the same map
// from the fake compiler report (see build.py).
unsigned packetId(unsigned branch, unsigned branches);
} // namespace sim

struct input_stream_uint32 { sim::Channel *c; };
struct output_stream_uint32 { sim::Channel *c; };
struct output_pktstream { sim::Channel *c; unsigned id; };

inline uint32 readincr(input_stream_uint32 *s, bool &last) {
  while (s->c->q.empty()) sim::yield();
  sim::Word w = s->c->q.front();
  s->c->q.pop_front();
  ++s->c->words;
  ++sim::progress;
  last = w.last;
  sim::busy();
  return w.data;
}
inline uint32 readincr(input_stream_uint32 *s) { bool last; return readincr(s, last); }
template <class S> inline void writeincr(S *s, uint32 v, bool last = false) {
  while (s->c->full()) sim::yield();
  s->c->q.push_back({v, last});
  ++sim::progress;
  sim::busy();
}
inline unsigned getPacketid(output_pktstream *s, unsigned) { return s->id; }
inline void writeHeader(output_pktstream *s, unsigned type, unsigned id) {
  uint32 h = (id & 31) | (type << 12) | (5u << 16) | (9u << 21); // some source tile
  h |= (__builtin_parity(h) ? 0u : 1u) << 31;                    // odd parity
  writeincr(s, h, false);
}

namespace adf {
struct stream {};
struct pktstream {};
struct ratio {};
enum plio_type { plio_32_bits = 32, plio_64_bits = 64, plio_128_bits = 128 };

struct Port { std::shared_ptr<sim::Node> node; unsigned index; bool output; };
struct Ports {
  std::shared_ptr<sim::Node> *node; bool output;
  Port operator[](unsigned i) const { return {*node, i, output}; }
};
struct Element {
  std::shared_ptr<sim::Node> node;
  Ports in{&node, false}, out{&node, true};
  Element() {}
  Element(const Element &o) : node(o.node) {}
  Element &operator=(const Element &o) { node = o.node; return *this; }
};

template <class T> struct Argument;
template <> struct Argument<input_stream_uint32 *> { static constexpr bool input = true; };
template <> struct Argument<output_stream_uint32 *> { static constexpr bool input = false; };
template <> struct Argument<output_pktstream *> { static constexpr bool input = false; };

struct kernel : Element {
  template <class... A> static kernel create(void (*fn)(A...)) {
    kernel k;
    k.node = sim::make(sim::Node::Kernel, "kernel");
    k.node->run = [fn](sim::Node &n) {
      unsigned in = 0, out = 0;
      std::tuple<std::remove_pointer_t<A>...> streams{bind<std::remove_pointer_t<A>>(n, in, out)...};
      if (in != n.in.size() || out != n.out.size()) sim::fail("kernel " + n.name + " and graph disagree on the number of streams");
      std::apply([&](auto &...s) { for (;;) fn(&s...); }, streams);
    };
    return k;
  }
  template <class S> static S bind(sim::Node &n, unsigned &in, unsigned &out);
};
struct input_plio : Element {
  static input_plio create(const std::string &name, plio_type bits, const char *) {
    input_plio p; p.node = sim::make(sim::Node::PlioIn, name); p.node->bits = bits; return p;
  }
};
struct output_plio : Element {
  static output_plio create(const std::string &name, plio_type bits, const char *) {
    output_plio p; p.node = sim::make(sim::Node::PlioOut, name); p.node->bits = bits; return p;
  }
};
template <int N> struct pktsplit : Element {
  static pktsplit create() { pktsplit s; s.node = sim::make(sim::Node::Split, "split"); s.node->out.resize(N); return s; }
};
template <int N> struct pktmerge : Element {
  static pktmerge create() { pktmerge s; s.node = sim::make(sim::Node::Merge, "merge"); s.node->in.resize(N); return s; }
};

template <class From, class To = From> struct connect {
  std::shared_ptr<sim::Channel> channel = std::make_shared<sim::Channel>();
  bool packetIn = std::is_same<To, pktstream>::value;
  connect(Port from, Port to) {
    if (!from.output || to.output) sim::fail("connection runs the wrong way");
    auto &a = sim::slot(from.node->out, from.index), &b = sim::slot(to.node->in, to.index);
    if (a || b) sim::fail("port of " + from.node->name + " or " + to.node->name + " is connected twice");
    a = b = channel;
    channel->name = from.node->name + "[" + std::to_string(from.index) + "]->" + to.node->name + "[" + std::to_string(to.index) + "]";
  }
};
template <class C> struct FifoDepth {
  C &c;
  void operator=(int words) { c.channel->capacity = words; }
};
template <class C> FifoDepth<C> fifo_depth(C &c) { return {c}; }
struct fifo {};
struct ss_fifo {};
struct Ignore {
  void operator=(int) {}
  void operator=(std::initializer_list<ss_fifo>) {}
};
template <class T, class C> Ignore location(C &) { return {}; }
template <class T> Ignore runtime(kernel &) { return {}; }
struct Source {
  kernel &k;
  void operator=(const char *file) { k.node->name = file; }
};
inline Source source(kernel &k) { return {k}; }
struct graph {};

template <> inline input_stream_uint32 kernel::bind<input_stream_uint32>(sim::Node &n, unsigned &in, unsigned &) {
  return {sim::slot(n.in, in++).get()};
}
template <> inline output_stream_uint32 kernel::bind<output_stream_uint32>(sim::Node &n, unsigned &, unsigned &out) {
  return {sim::slot(n.out, out++).get()};
}
template <> output_pktstream kernel::bind<output_pktstream>(sim::Node &n, unsigned &in, unsigned &out);
} // namespace adf
