#include "simulator.h"
#include "adf.h"
#include "kernels.h"
#include "project.h"
#include "Vtop.h"
#include "verilated.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <random>
#include <ucontext.h>

namespace sim {
// ---------------------------------------------------------------- AIE graph
std::vector<std::shared_ptr<Node>> nodes;
uint64_t progress = 0;
static Options opt;
static std::mt19937_64 rng;
static uint64_t now = 0, lastProgressCycle = 0, lastProgress = 0;
static std::map<std::string, std::pair<uint64_t, uint64_t>> kernelCalls;

[[noreturn]] void fail(const std::string &message) {
  printf("SIM FAILED at cycle %lu: %s\n", (unsigned long)now, message.c_str());
  for (auto &n : nodes)
    for (auto &c : n->in)
      if (c && !c->q.empty()) printf("  %s holds %zu of %zu words\n", c->name.c_str(), c->q.size(), c->capacity);
  fflush(stdout);
  _Exit(1);
}
std::shared_ptr<Node> make(Node::Kind kind, const std::string &name) {
  auto n = std::make_shared<Node>();
  n->kind = kind; n->name = name;
  nodes.push_back(n);
  return n;
}
// Not the identity, so that a mix-up of branch and ID shows. Same as build.py.
unsigned packetId(unsigned branch, unsigned branches) { return (branches - 1 - branch + 3) % 32; }

struct Fiber { ucontext_t context; std::vector<char> stack; std::shared_ptr<Node> node; int pause = 0; };
static std::vector<std::unique_ptr<Fiber>> fibers;
static ucontext_t scheduler;
static Fiber *current = nullptr;
void yield() { swapcontext(&current->context, &scheduler); }
void busy() { if (int(rng() % 100) < opt.busyPercent) { current->pause = rng() % 40; yield(); } }
static void fiberMain() { current->node->run(*current->node); }

struct SplitState { int target = -1; uint64_t blocked = 0; };
struct MergeState { int source = -1; bool header = true; };
static std::map<Node *, SplitState> splits;
static std::map<Node *, MergeState> merges;

static void stepSplit(Node &n) {
  auto &s = splits[&n];
  auto &in = *n.in[0];
  if (in.q.empty()) return;
  Word w = in.q.front();
  if (s.target < 0) {
    for (unsigned i = 0; i < n.out.size(); ++i)
      if (packetId(i, n.out.size()) == (w.data & 31)) s.target = i;
    if (s.target < 0) fail("packet split " + in.name + " got unknown packet ID " + std::to_string(w.data & 31));
    if (!__builtin_parity(w.data) || w.last) fail("bad packet header on " + in.name);
    in.q.pop_front();
    return;
  }
  auto &out = *n.out[s.target];
  // Credits promise that a packet always finds room. Blocking here would stall
  // every other lane of the PLIO, and can deadlock.
  if (out.full()) { if (++s.blocked == 1) fail("receive FIFO overflow: " + out.name); return; }
  out.q.push_back(w);
  in.q.pop_front();
  if (w.last) s.target = -1;
}
static void stepMerge(Node &n) {
  auto &m = merges[&n];
  auto &out = *n.out[0];
  if (out.full()) return;
  if (m.source < 0) {
    unsigned first = rng() % n.in.size();
    for (unsigned i = 0; i < n.in.size() && m.source < 0; ++i)
      if (!n.in[(first + i) % n.in.size()]->q.empty()) m.source = (first + i) % n.in.size();
    if (m.source < 0) return;
  }
  auto &in = *n.in[m.source];
  if (in.q.empty()) return;
  Word w = in.q.front(); in.q.pop_front();
  out.q.push_back(w);
  if (w.last) m.source = -1;
}
static void stepAie() {
  std::shuffle(fibers.begin(), fibers.end(), rng);
  for (auto &f : fibers) {
    if (f->pause > 0) { --f->pause; continue; }
    current = f.get();
    swapcontext(&scheduler, &f->context);
  }
  for (auto &n : nodes) {
    if (n->kind == Node::Split) stepSplit(*n);
    if (n->kind == Node::Merge) stepMerge(*n);
  }
}

// ---------------------------------------------------------------- RTL ports
static Vtop *top;
template <class T> static void get(const T &s, uint32_t *w, int n) { uint64_t v = s; w[0] = uint32_t(v); if (n > 1) w[1] = uint32_t(v >> 32); }
template <std::size_t N> static void get(const VlWide<N> &s, uint32_t *w, int n) { for (int i = 0; i < n; ++i) w[i] = s[i]; }
template <class T> static void put(T &s, const uint32_t *w, int n) { uint64_t v = w[0]; if (n > 1) v |= uint64_t(w[1]) << 32; s = T(v); }
template <std::size_t N> static void put(VlWide<N> &s, const uint32_t *w, int n) { for (int i = 0; i < n; ++i) s[i] = w[i]; }

using Get = std::function<uint64_t()>;
using Set = std::function<void(uint64_t)>;
using Data = std::function<void(uint32_t *)>;
struct Stream {
  std::string name, plio; bool toAie; int words;
  Get readyOrValid; Set drive; Data data; Get last; Set setLast; Get keep; Set setKeep;
  std::shared_ptr<Node> node;
  std::vector<uint32_t> beat; int filled = 0; bool ends = false; // RTL input register
  uint64_t beats = 0;
};
struct Master {
  std::string name;
  Get arvalid, araddr, arlen, arid, arsize, awvalid, awaddr, awlen, awid, awsize, wvalid, wlast, rready, bready;
  Set arready, awready, wready, rvalid, rid, rlast, bvalid, bid;
  Data rdata, wdata, wstrb;
  struct Read { uint64_t addr, id, due, bytes; int beats; };
  struct Write { uint64_t addr, id, due, bytes; int beats; };
  std::deque<Read> reads; std::deque<Write> writes, responses;
  bool rv = false, bv = false, arr = false, awr = false, wr = false;
  uint32_t rbuf[8]; uint64_t readBeats = 0, writeBeats = 0, bursts = 0, inFlight = 0;
};
static std::vector<Stream> streams;
static std::vector<Master> masters;
static void bindPorts() {
#include "ports.inc"
}

static const uint64_t memoryBase = 0x100000;
static std::vector<uint8_t> memory;
static uint8_t *at(uint64_t addr, uint64_t size) {
  if (addr < memoryBase || addr + size > memoryBase + memory.size()) {
    char text[64]; snprintf(text, sizeof text, "memory access outside allocation: 0x%lx", (unsigned long)addr);
    fail(text);
  }
  return memory.data() + (addr - memoryBase);
}
static void checkBurst(const std::string &name, uint64_t addr, int beats, uint64_t size) {
  if (size > 5) fail(name + ": beat wider than the bus");
  uint64_t bytes = 1ull << size;
  if ((addr >> 12) != ((addr / bytes * bytes + beats * bytes - 1) >> 12)) fail(name + ": burst crosses a 4 KiB page");
}

static void tick() {
  // AIE runs about four times faster than the PL.
  for (int i = 0; i < 4; ++i) stepAie();

  for (auto &s : streams) {
    auto &c = s.toAie ? *s.node->out[0] : *s.node->in[0];
    if (s.toAie) s.drive(c.q.size() + s.words + 4 <= c.capacity);
    else {
      // The PLIO collects whole beats of its own width; TLAST closes a short one.
      while (s.filled < s.words && !c.q.empty()) {
        s.beat[s.filled++] = c.q.front().data;
        bool last = c.q.front().last;
        c.q.pop_front();
        if (last) {
          int unit = s.node->bits / 32;
          while (s.filled % std::min(unit, s.words)) s.beat[s.filled++] = 0;
          s.ends = s.filled == s.words;
          if (!s.ends && s.setLast) fail("record ends inside a beat of " + s.name);
          if (s.ends) break;
        }
      }
      bool valid = s.filled == s.words;
      s.drive(valid);
      s.data(s.beat.data());
      if (s.setLast) { s.setLast(s.ends); s.setKeep(~0ull); }
    }
  }
  for (auto &m : masters) {
    m.arr = m.reads.size() < 64 && rng() % 8; m.awr = m.writes.size() < 64 && rng() % 8; m.wr = !m.writes.empty() && rng() % 8;
    m.arready(m.arr); m.awready(m.awr); m.wready(m.wr);
    if (!m.rv && !m.reads.empty() && m.reads.front().due <= now && rng() % 8) {
      auto &r = m.reads.front();
      memcpy(m.rbuf, at(r.addr / 32 * 32, 32), 32);
      m.rv = true;
    }
    m.rvalid(m.rv);
    if (m.rv) { m.rid(m.reads.front().id); m.rlast(m.reads.front().beats == 1); m.rdata(m.rbuf); }
    if (!m.bv && !m.responses.empty() && m.responses.front().due <= now) m.bv = true;
    m.bvalid(m.bv);
    if (m.bv) m.bid(m.responses.front().id);
  }
  top->clock = 0;
  top->eval();

  struct Beat { bool fire; uint32_t w[64]; bool last; uint64_t keep; };
  static std::vector<Beat> beats;
  beats.resize(streams.size());
  for (size_t i = 0; i < streams.size(); ++i) {
    auto &s = streams[i];
    auto &c = s.toAie ? *s.node->out[0] : *s.node->in[0];
    beats[i].fire = s.readyOrValid() && (s.toAie ? c.q.size() + s.words + 4 <= c.capacity : s.filled == s.words);
    if (beats[i].fire && s.toAie) {
      s.data(beats[i].w);
      beats[i].last = s.last ? s.last() : false;
      beats[i].keep = s.keep ? s.keep() : ~0ull;
    }
  }
  struct Bus { bool ar, aw, w, r, b, wl; uint64_t ara, arl, ari, ars, awa, awl, awi, aws; uint32_t wd[8], ws; };
  static std::vector<Bus> buses;
  buses.resize(masters.size());
  for (size_t i = 0; i < masters.size(); ++i) {
    auto &m = masters[i]; auto &b = buses[i];
    b.ar = m.arr && m.arvalid(); b.aw = m.awr && m.awvalid(); b.w = m.wr && m.wvalid(); b.r = m.rv && m.rready(); b.b = m.bv && m.bready();
    if (b.ar) { b.ara = m.araddr(); b.arl = m.arlen() + 1; b.ari = m.arid(); b.ars = m.arsize(); }
    if (b.aw) { b.awa = m.awaddr(); b.awl = m.awlen() + 1; b.awi = m.awid(); b.aws = m.awsize(); }
    if (b.w) { m.wdata(b.wd); m.wstrb(&b.ws); b.wl = m.wlast(); }
  }
  top->clock = 1;
  top->eval();
  ++now;

  for (size_t i = 0; i < streams.size(); ++i) {
    if (!beats[i].fire) continue;
    auto &s = streams[i];
    ++s.beats; ++progress;
    if (s.toAie) {
      int n = 0;
      while (n < s.words && (beats[i].keep >> (4 * n) & 15)) ++n;
      if (n == 0) fail("empty beat on " + s.name);
      for (int k = 0; k < n; ++k) s.node->out[0]->q.push_back({beats[i].w[k], beats[i].last && k + 1 == n});
    } else { s.filled = 0; s.ends = false; }
  }
  for (size_t i = 0; i < masters.size(); ++i) {
    auto &m = masters[i]; auto &b = buses[i];
    m.inFlight += m.reads.size();
    if (b.ar) { ++m.bursts; checkBurst(m.name, b.ara, b.arl, b.ars); m.reads.push_back({b.ara, b.ari, now + opt.memoryLatency + rng() % 20, 1ull << b.ars, int(b.arl)}); }
    if (b.aw) { checkBurst(m.name, b.awa, b.awl, b.aws); m.writes.push_back({b.awa, b.awi, 0, 1ull << b.aws, int(b.awl)}); }
    if (b.r) {
      auto &r = m.reads.front(); ++m.readBeats;
      r.addr = r.addr / r.bytes * r.bytes + r.bytes;
      if (--r.beats == 0) m.reads.pop_front();
      m.rv = false;
    }
    if (b.w) {
      auto &w = m.writes.front(); ++m.writeBeats;
      uint8_t *p = at(w.addr / 32 * 32, 32);
      for (int k = 0; k < 32; ++k) if (b.ws >> k & 1) p[k] = reinterpret_cast<uint8_t *>(b.wd)[k];
      w.addr = w.addr / w.bytes * w.bytes + w.bytes;
      if (b.wl != (--w.beats == 0)) fail(m.name + ": WLAST does not match AWLEN");
      if (b.wl) { w.due = now + opt.memoryLatency / 2; m.responses.push_back(w); m.writes.pop_front(); }
    }
    if (b.b) { m.responses.pop_front(); m.bv = false; }
  }
  if (progress != lastProgress) { lastProgress = progress; lastProgressCycle = now; }
  if (now > opt.maxCycles) fail("cycle limit");
}

// ---------------------------------------------------------------- driver side
struct Device : Memory {
  uint64_t next = memoryBase;
  void copyToDevice(uint64_t dst, const uint8_t *src, uint32_t n) override { if (n) memcpy(at(dst, n), src, n); }
  void copyFromDevice(uint8_t *dst, uint64_t src, uint32_t n) override {
    for (int i = 0; i < 20; ++i) tick();
    if (n) memcpy(dst, at(src, n), n);
    // The driver polls its result here, so a stuck system is noticed here.
    if (now - lastProgressCycle > 200000) fail("deadlock: no stream moved for 200000 cycles");
  }
  void writeReg32(uint64_t addr, uint32_t v) override {
    top->s_axil_mgmt_hardcilk_AWADDR = addr; top->s_axil_mgmt_hardcilk_WDATA = v; top->s_axil_mgmt_hardcilk_WSTRB = 15;
    bool aw = true, w = true;
    top->s_axil_mgmt_hardcilk_BREADY = 1;
    for (bool done = false; !done;) {
      top->s_axil_mgmt_hardcilk_AWVALID = aw; top->s_axil_mgmt_hardcilk_WVALID = w;
      top->clock = 0; top->eval();
      bool fa = aw && top->s_axil_mgmt_hardcilk_AWREADY, fw = w && top->s_axil_mgmt_hardcilk_WREADY;
      done = top->s_axil_mgmt_hardcilk_BVALID;
      tick();
      aw &= !fa; w &= !fw;
    }
    top->s_axil_mgmt_hardcilk_BREADY = 0;
  }
  uint32_t readReg32(uint64_t addr) override {
    top->s_axil_mgmt_hardcilk_ARADDR = addr;
    bool ar = true;
    top->s_axil_mgmt_hardcilk_RREADY = 1;
    for (;;) {
      top->s_axil_mgmt_hardcilk_ARVALID = ar;
      top->clock = 0; top->eval();
      bool fa = ar && top->s_axil_mgmt_hardcilk_ARREADY, done = top->s_axil_mgmt_hardcilk_RVALID;
      uint32_t v = top->s_axil_mgmt_hardcilk_RDATA;
      tick();
      ar &= !fa;
      if (done) { top->s_axil_mgmt_hardcilk_RREADY = 0; return v; }
    }
  }
  void writeReg64(uint64_t a, uint64_t v) override { writeReg32(a, uint32_t(v)); writeReg32(a + 4, uint32_t(v >> 32)); }
  uint64_t readReg64(uint64_t a) override { uint64_t lo = readReg32(a); return lo | uint64_t(readReg32(a + 4)) << 32; }
  uint64_t allocateMemFPGA(uint64_t size, uint64_t alignment) override {
    alignment = std::max<uint64_t>(alignment, 64);
    uint64_t a = (next + alignment - 1) / alignment * alignment;
    next = a + size;
    if (next > memoryBase + memory.size()) fail("simulated memory is full");
    return a;
  }
};

Options parseOptions(int argc, char **argv) {
  Options o;
  for (int i = 1; i + 1 < argc; ++i) {
    std::string a = argv[i];
    if (a == "--seed") o.seed = strtoull(argv[i + 1], 0, 0);
    if (a == "--max-cycles") o.maxCycles = strtoull(argv[i + 1], 0, 0);
    if (a == "--busy") o.busyPercent = atoi(argv[i + 1]);
    if (a == "--latency") o.memoryLatency = atoi(argv[i + 1]);
  }
  return o;
}

static std::unique_ptr<simpleGraph> graph;
uint64_t cycles() { return now; }

std::shared_ptr<Memory> open(const Options &options) {
  opt = options;
  rng.seed(opt.seed);
  memory.assign(256u << 20, 0);
  graph = std::make_unique<simpleGraph>();
  top = new Vtop;
  bindPorts();
  for (auto &n : nodes) {
    for (auto &c : n->in) if (!c) fail("unconnected input of " + n->name);
    for (auto &c : n->out) if (!c) fail("unconnected output of " + n->name);
    if (n->kind == Node::PlioIn) n->out[0]->capacity = 72;
    if (n->kind != Node::Kernel) continue;
    if (n->in.size() > 2 || n->out.size() > 2) fail("kernel " + n->name + " has more than two streams in one direction");
    auto f = std::make_unique<Fiber>();
    f->node = n; f->stack.resize(256 << 10);
    getcontext(&f->context);
    f->context.uc_stack.ss_sp = f->stack.data(); f->context.uc_stack.ss_size = f->stack.size(); f->context.uc_link = &scheduler;
    makecontext(&f->context, fiberMain, 0);
    fibers.push_back(std::move(f));
  }
  size_t plios = 0;
  for (auto &n : nodes) plios += n->kind == Node::PlioIn || n->kind == Node::PlioOut;
  if (plios != streams.size()) fail("graph has " + std::to_string(plios) + " PLIOs, connectivity.cfg connects " + std::to_string(streams.size()));
  for (auto &s : streams) {
    for (auto &n : nodes) if (n->name == s.plio) s.node = n;
    if (!s.node) fail("no PLIO " + s.plio);
    if ((s.node->kind == Node::PlioIn) != s.toAie) fail("direction of " + s.plio + " and " + s.name + " differ");
    s.beat.resize(64);
  }
  top->reset = 1;
  for (int i = 0; i < 10; ++i) tick();
  top->reset = 0;
  for (int i = 0; i < 10; ++i) tick();
  return std::make_shared<Device>();
}

void finish() {
  auto memoryBusy = [] {
    return std::any_of(masters.begin(), masters.end(), [](const Master &m) { return !m.reads.empty() || !m.writes.empty() || !m.responses.empty(); });
  };
  while (now - lastProgressCycle < 5000 || (memoryBusy() && now - lastProgressCycle < 200000)) tick();
  for (auto &n : nodes)
    for (auto &c : n->in)
      if (c && !c->q.empty() && n->kind != Node::Kernel) fail("words left in " + c->name);
  for (auto &s : splits) if (s.second.target >= 0) fail("unfinished packet in a split");
  for (auto &m : merges) if (m.second.source >= 0) fail("unfinished packet in a merge");
  for (auto &s : streams) if (s.filled) fail("incomplete record on " + s.name);
  for (auto &m : masters) if (!m.reads.empty() || !m.writes.empty() || !m.responses.empty()) fail("unfinished transaction on " + m.name);
  printf("finished after %lu cycles\n", (unsigned long)now);
  for (auto &n : nodes)
    if (n->kind == Node::Kernel)
      for (auto &c : n->in) printf("  %-50s %8lu words\n", c->name.c_str(), (unsigned long)c->words);
  for (auto &s : streams) printf("  %-50s %8lu beats\n", s.name.c_str(), (unsigned long)s.beats);
  for (auto &m : masters) printf("  %-50s %8lu read, %lu written beats, %.1f reads in flight\n", m.name.c_str(), (unsigned long)m.readBeats, (unsigned long)m.writeBeats, double(m.inFlight) / now);
}
} // namespace sim

template <> output_pktstream adf::kernel::bind<output_pktstream>(sim::Node &n, unsigned &, unsigned &out) {
  // The packet ID is a property of the merge input this port feeds.
  auto channel = sim::slot(n.out, out++).get();
  for (auto &m : sim::nodes)
    if (m->kind == sim::Node::Merge)
      for (unsigned i = 0; i < m->in.size(); ++i)
        if (m->in[i].get() == channel) return {channel, sim::packetId(i, m->in.size())};
  sim::fail("packet output of " + n.name + " does not feed a merge");
}
