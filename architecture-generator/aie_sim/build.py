#!/usr/bin/env python3
"""Generate a HardCilk AIE project from a descriptor and build a native simulator for it.

    build.py DESCRIPTOR KERNEL_DIR MAIN.cpp OUT_DIR [--classpath CP] [--rtl-only]

KERNEL_DIR holds kernels.h, the kernels and their headers. MAIN.cpp uses the HardCilk
driver through simulator.h. The generator runs from CP (or `sbt runMain`). No Xilinx
tool is needed: packet IDs, normally assigned by aiecompiler, are made up here.
"""
import argparse, json, os, re, shutil, subprocess, sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
GENERATOR = HERE.parent

def packet_id(branch, branches):  # same as sim::packetId
    return (branches - 1 - branch + 3) % 32

def run(cmd, **kw):
    r = subprocess.run([str(c) for c in cmd], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, **kw)
    if r.returncode:
        sys.exit(f"{' '.join(map(str, cmd))[:300]}\n{r.stdout[-6000:]}")
    return r.stdout

def generate(args, flags):
    axi = json.loads(args.descriptor.read_text())["maximumAXIPorts"]
    a = ["-r", axi, "-o", args.out, args.descriptor, *flags]
    if args.classpath:
        out = run(["java", "-Xmx6g", "-Xss8m", "-cp", args.classpath, "HardCilk.HardCilkEmitter", *a], cwd=GENERATOR)
    else:
        out = run(["sbt", "runMain HardCilk.HardCilkEmitter " + " ".join(map(str, a))], cwd=GENERATOR)
    if "failed:" in out:
        sys.exit(out[-3000:])

def fake_packet_report(project_h, path):
    """The part of aiecompiler's packet_switching_report.json that the generator reads."""
    entries = []
    for kind, n, name in re.findall(r"^\s*pkt(split|merge)<(\d+)> (\w+);", project_h, re.M):
        side, key, port = ("Output", "Split", "out") if kind == "split" else ("Input", "Merge", "in")
        for i in range(int(n)):
            entries.append({side: {key: name, "PortName": f"{name}.{port}[{i}]"}, "PacketID": [packet_id(i, int(n))]})
    path.write_text(json.dumps({"Internal": entries}, indent=1))

def ports(verilog, top, connectivity, path):
    header = re.search(rf"^module {top} \(.*?^\);(.*?)^endmodule", verilog, re.M | re.S).group(1)
    width = {m[2]: int(m[1] or 0) + 1 for m in re.findall(r"^\s*(input|output) (?:wire |reg )?(?:\[(\d+):0\] )?(\w+);", header, re.M)}
    links = dict()
    for a, b in re.findall(r"^sc=([\w.]+):([\w.]+)$", connectivity, re.M):
        plio, rtl = (a, b) if a.startswith("ai_engine_0") else (b, a)
        links[rtl.split(".")[1]] = (plio.split(".")[1], rtl == a)
    out = []
    for name, (plio, to_aie) in sorted(links.items()):
        w = width[f"{name}_TDATA"] // 32
        assert width[f"{name}_TDATA"] % 32 == 0, name
        s = f"top->{name}"
        rd = lambda p: f"[]{{ return uint64_t(top->{name}_{p}); }}" if f"{name}_{p}" in width else "nullptr"
        wr = lambda p: f"[](uint64_t v) {{ top->{name}_{p} = v; }}" if f"{name}_{p}" in width else "nullptr"
        keep = "nullptr"
        if to_aie and f"{name}_TKEEP" in width:
            k = max(1, width[f"{name}_TKEEP"] // 32)
            keep = f"[]{{ uint32_t w[8] = {{}}; get({s}_TKEEP, w, {min(k, 2)}); return uint64_t(w[0]) | uint64_t(w[1]) << 32; }}" if width[f"{name}_TKEEP"] <= 64 else "nullptr"
        if to_aie:
            out.append(f'streams.push_back({{"{name}", "{plio}", true, {w}, {rd("TVALID")}, {wr("TREADY")}, [](uint32_t *d) {{ get({s}_TDATA, d, {w}); }}, {rd("TLAST")}, nullptr, {keep}, nullptr}});')
        else:
            assert width.get(f"{name}_TKEEP", 4) <= 32, name
            keep = f"[](uint64_t) {{ top->{name}_TKEEP = {(1 << width[f'{name}_TKEEP']) - 1}u; }}" if f"{name}_TKEEP" in width else "[](uint64_t) {}"
            out.append(f'streams.push_back({{"{name}", "{plio}", false, {w}, {rd("TREADY")}, {wr("TVALID")}, [](uint32_t *d) {{ put({s}_TDATA, d, {w}); }}, nullptr, {wr("TLAST")}, nullptr, {keep}}});')
    unlinked = sorted(n[:-7] for n in width if n.endswith("_TVALID") and n[:-7] not in links)
    if unlinked:
        sys.exit(f"RTL streams missing from connectivity.cfg: {unlinked}")
    for name in sorted(n[:-8] for n in width if re.fullmatch(r"m_axi_\d+_ARVALID", n)):
        assert width[f"{name}_RDATA"] == 256
        rd = lambda p: f"[]{{ return uint64_t(top->{name}_{p}); }}" if f"{name}_{p}" in width else "[]{ return uint64_t(0); }"
        wr = lambda p: f"[](uint64_t v) {{ top->{name}_{p} = v; }}" if f"{name}_{p}" in width else "[](uint64_t) {}"
        gets = ", ".join(rd(p) for p in "ARVALID ARADDR ARLEN ARID ARSIZE AWVALID AWADDR AWLEN AWID AWSIZE WVALID WLAST RREADY BREADY".split())
        sets = ", ".join(wr(p) for p in "ARREADY AWREADY WREADY RVALID RID RLAST BVALID BID".split())
        out.append(f'masters.push_back({{"{name}", {gets}, {sets}, [](uint32_t *d) {{ put(top->{name}_RDATA, d, 8); }}, [](uint32_t *d) {{ get(top->{name}_WDATA, d, 8); }}, [](uint32_t *d) {{ get(top->{name}_WSTRB, d, 1); }}}});')
    path.write_text("\n".join(out) + "\n")
    # The XML must describe the same stream ports.
    return {n: width[f"{n}_TDATA"] for n in links}

def main():
    p = argparse.ArgumentParser()
    p.add_argument("descriptor", type=Path); p.add_argument("kernels", type=Path); p.add_argument("main", type=Path); p.add_argument("out", type=Path)
    p.add_argument("--classpath", default=os.environ.get("HARDCILK_CLASSPATH", ""))
    args = p.parse_args()
    for k in ("descriptor", "kernels", "main", "out"):
        setattr(args, k, getattr(args, k).resolve())
    top = json.loads(args.descriptor.read_text())["name"]
    stem = args.descriptor.stem
    project = args.out / f"{stem}_hardcilk_output"
    shutil.rmtree(project, ignore_errors=True)
    args.out.mkdir(parents=True, exist_ok=True)

    generate(args, ["-k"])
    software = project / "software" / f"aie_{stem}"
    aie = software / "src" / "aie"
    report = args.out / "packet_report.json"
    fake_packet_report((aie / "project.h").read_text(), report)
    generate(args, ["-g", "--aie-packet-report", report])

    rtl = project / "rtl"
    widths = ports((rtl / f"{top}.v").read_text(), top, (software / "connectivity.cfg").read_text(), args.out / "ports.inc")
    xml = dict(re.findall(r'<port name="(\w+)" mode="\w+" dataWidth="(\d+)" portType="stream"/>', (software / "scripts" / "xml" / f"{top}.xml").read_text()))
    if {k: int(v) for k, v in xml.items()} != widths:
        sys.exit(f"kernel XML and RTL disagree: {set((k, int(v)) for k, v in xml.items()) ^ set(widths.items())}")
    axi_xml = len(re.findall(r'<port name="m_axi_', (software / "scripts" / "xml" / f"{top}.xml").read_text()))
    axi_rtl = (args.out / "ports.inc").read_text().count("masters.push_back")
    if axi_xml != axi_rtl:
        sys.exit(f"kernel XML lists {axi_xml} AXI masters, RTL has {axi_rtl}")

    driver = GENERATOR / "software_template" / "driver"
    host = next(software.rglob("FullSysGenDescriptor.h")).parent
    includes = [HERE, HERE / "include", args.kernels, aie, driver / "include", host]
    sources = [HERE / "simulator.cpp", driver / "src" / "hardCilkDriver.cpp", args.main, *sorted(args.kernels.glob("*.cc"))]
    memories = [f for f in sorted(rtl.glob("*.v")) + sorted(rtl.glob("*.sv")) if f.name not in (f"{top}.v", "empty.sv", "DualPortBRAM.v")]
    memories.append(GENERATOR / "src" / "main" / "resources" / "DualPortBRAM_sim.v")
    run(["verilator", "--cc", "--exe", "--build", "-j", "8", "-O3", "--x-assign", "fast", "--x-initial", "fast", "-Wno-fatal", "-Wno-lint",
         "-MAKEFLAGS", "VK_PCH_I_FAST= VK_PCH_I_SLOW=", "--prefix", "Vtop",
         "--top-module", top, "--Mdir", args.out / "obj", "-CFLAGS", "-std=c++17 -O1 -w " + " ".join(f"-I{i}" for i in includes) + f" -I{args.out}",
         "-o", args.out / "simulate", rtl / f"{top}.v", *memories, *sources])
    print(args.out / "simulate")

if __name__ == "__main__":
    main()
