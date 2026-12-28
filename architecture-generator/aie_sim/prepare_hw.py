#!/usr/bin/env python3
"""Assemble a VCK5000 hardware project from a descriptor, AIE kernels and a template project.

    prepare_hw.py aie   DESCRIPTOR KERNEL_DIR TEMPLATE OUT   # AIE project; then compile libadf.a
    prepare_hw.py rtl   OUT                                  # RTL with the compiler's packet IDs

TEMPLATE provides Makefile, scripts/, src/host and src/aie/project.cpp. Between the two
steps run `make libadf.a`; afterwards `make all` links the bitstream.
"""
import json, os, re, shutil, subprocess, sys
from pathlib import Path

GENERATOR = Path(__file__).resolve().parent.parent

def generate(descriptor, out, flags):
    axi = json.loads(descriptor.read_text())["maximumAXIPorts"]
    args = ["-r", str(axi), "-o", str(out), str(descriptor), *flags]
    cp = os.environ.get("HARDCILK_CLASSPATH")
    cmd = ["java", "-Xmx12g", "-Xss8m", "-cp", cp, "HardCilk.HardCilkEmitter", *args] if cp else ["sbt", "runMain HardCilk.HardCilkEmitter " + " ".join(args)]
    r = subprocess.run(cmd, cwd=GENERATOR, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    (out / f"generate{flags[0]}.log").write_text(r.stdout)
    if r.returncode or "failed:" in r.stdout:
        sys.exit(r.stdout[-3000:])

def aie(descriptor, kernels, template, out):
    descriptor, kernels, template, out = (Path(p).resolve() for p in (descriptor, kernels, template, out))
    out.mkdir(parents=True)
    descriptor = Path(shutil.copy(descriptor, out))
    generate(descriptor, out, ["-k"])
    for item in ("Makefile", "xrt.ini"):
        shutil.copy(template / item, out)
    shutil.copytree(template / "scripts", out / "scripts", ignore=shutil.ignore_patterns("xml"))
    shutil.copytree(template / "src/host", out / "src/host", ignore=shutil.ignore_patterns("build"))
    software = out / f"{descriptor.stem}_hardcilk_output/software/aie_{descriptor.stem}"
    shutil.copytree(software, out, dirs_exist_ok=True)
    shutil.copytree(kernels, out / "src/aie/kernels")
    shutil.move(out / "src/aie/kernels/kernels.h", out / "src/aie/kernels.h")
    shutil.copy(template / "src/aie/project.cpp", out / "src/aie")

def rtl(out):
    out = Path(out).resolve()
    descriptor = next(p for p in out.glob("*.json") if "taskDescriptors" in p.read_text())
    generate(descriptor, out, ["-g", "--aie-packet-report", str(out / "Work/reports/packet_switching_report.json")])
    top = json.loads(descriptor.read_text())["name"]
    dst = out / "src/rtl" / top
    shutil.rmtree(dst, ignore_errors=True)
    shutil.copytree(out / f"{descriptor.stem}_hardcilk_output/rtl", dst)
    # Vitis kernels have an active-low reset (same patch as generate_aie_real.fish).
    f = dst / f"{top}.v"
    text = f.read_text()
    m = re.search(rf"(^module {top}\s*\(.*?\);)(.*?)(\nendmodule)", text, re.M | re.S)
    body, n = re.subn(r"^(\s*)input(\s+wire)?\s+reset\s*;", r"\1input\2 reset_n;\n\1wire reset = ~reset_n;", m[2], count=1, flags=re.M)
    assert n == 1
    f.write_text(text[:m.start()] + re.sub(r"\breset\b", "reset_n", m[1]) + body + m[3] + text[m.end():])

{"aie": aie, "rtl": rtl}[sys.argv[1]](*sys.argv[2:])
