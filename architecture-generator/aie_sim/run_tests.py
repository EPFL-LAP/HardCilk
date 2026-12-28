#!/usr/bin/env python3
"""Simulate generated projects with many lane and PLIO configurations.

    run_tests.py [FILTER] [--jobs N] [--out DIR]

Every configuration is generated, built with build.py and run with four seeds, which vary
input data, AIE and memory timing and packet arbitration. Then descriptors that must be
rejected are checked. Set HARDCILK_CLASSPATH to skip sbt start-up.
"""
import argparse, copy, json, os, re, subprocess, sys, tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
LANES = HERE.parent.parent / "run-descriptors" / "lanes"

def share(ports, lanes, **options):
    return dict(ports=ports.split(), lanes=lanes, **options)

def task(d, name):
    return next(t for t in d["taskDescriptors"] if t["name"] == name)

def fib(sharing=(), fib=(2, 2), cont=(1, 2), **changes):
    d = json.loads((LANES / "fib_2x2.json").read_text())
    d["plioSharing"] = list(sharing)
    for name, (pes, duplicate) in (("fib", fib), ("fib_cont0", cont)):
        task(d, name).update(numProcessingElements=pes, duplicate=duplicate)
    task(d, "fib").update(changes)
    return d

READERS = ("spmv_readrows", "spmv_readcolumns", "spmv_readvalues", "spmv_gather")
SPMV_PORTS = ("spmv_readrows.taskIn spmv_readrows.readSingle32Out spmv_readcolumns.readSingle32In spmv_readcolumns.readStream32Out "
              "spmv_readvalues.readStream32In spmv_readvalues.readStream32Out spmv_gather.readStream32In spmv_gather.readSingle32Out "
              "spmv_reduce.readSingle32In spmv_reduce.argOut spmv_reduce.argDataOut").split()

def spmv(sharing=(), rows=(2, 2), shared=()):
    d = json.loads((LANES / "spmv_24x2.json").read_text())
    d.update(plioSharing=list(sharing), maximumAXIPorts=6)
    task(d, "spmv_row").update(numProcessingElements=rows[0], duplicate=rows[1])
    for t in d["taskDescriptors"]:
        for side in t["sidesConfigs"]:
            if side["sideType"] == "scheduler":
                side["capacityVirtualQueue"] = 2048
    for name in shared:
        d["subPEList"][name]["rwRequest"]["shared"] = True
    return d

GOOD = {
    # The fib kernel is a plain hand-written one; its signature never changes.
    "fib_plain": fib(fib=(2, 1), cont=(1, 1)),
    "fib_2x2": json.loads((LANES / "fib_2x2.json").read_text()),
    "fib_defaults": fib(fib=(1, 4)),
    "fib_8way_input": fib([share("fib.taskIn fib.closureIn", 4), share("fib.taskOut fib.argOut", 4)]),
    "fib_two_ports_one_lane": fib([share("fib.taskIn fib.closureIn", 1), share("fib.taskOut fib.argOut", 1), share("fib_cont0.argOut fib_cont0.argDataOut", 1)],
                                  fib=(2, 1), cont=(1, 1)),
    "fib_across_pes": fib([share("fib.taskIn fib.closureIn", 8, fifoWords=8), share("fib.taskOut fib.argOut", 8), share("fib_cont0.taskIn", 4, creditReturnPort="argDataOut")],
                          fib=(2, 4), cont=(1, 4)),
    "fib_unshared_lanes": fib([share(p, 1) for p in "fib.taskIn fib.closureIn fib.taskOut fib.argOut fib_cont0.taskIn fib_cont0.argOut fib_cont0.argDataOut".split()],
                              fib=(2, 3)),
    "fib_fewer_lanes_than_duplicate": fib([share("fib.taskIn", 2), share("fib.closureIn", 1), share("fib.taskOut", 2), share("fib.argOut", 2), share("fib_cont0.taskIn", 2)],
                                          fib=(1, 4), cont=(1, 4)),
    "spmv_plain": spmv(rows=(2, 1)),
    "spmv_defaults": spmv(),
    "spmv_two_ports": spmv([share("spmv_reduce.argOut spmv_reduce.argDataOut", 4)]),
    "spmv_unshared_lanes": spmv([share(p, 1) for p in SPMV_PORTS], shared=("spmv_gather", "spmv_readvalues")),
    "spmv_shared_readers": spmv(shared=READERS),
    "spmv_1x4_shared_readers": spmv([share("spmv_gather.readSingle32Out", 2)], rows=(1, 4), shared=READERS),
    "spmv_1x8": spmv(rows=(1, 8)),
}

BAD = {
    "no AIE kernel 'foo'": fib([share("foo.taskIn", 4)]),
    "has no PL port 'mallocIn'": fib([share("fib.mallocIn", 4)]),
    "must divide the 4 lanes": fib([share("fib.taskIn", 3)]),
    "must divide each other": fib([share("fib.taskIn", 2)], fib=(2, 3)),
    "inputs and outputs cannot share": fib([share("fib.taskIn fib.argOut", 4)]),
    "more than once": fib([share("fib.argOut", 4), share("fib.spawnNext", 2)]),
    "duplicate must be > 0": fib(fib=(1, 0)),
    "unsupported fields: lane": fib([share("fib.taskIn", 4, lane=2)]),
    "more than two output streams": fib(mergedOutputs=[["taskOut", "argDataOut"]]),
    "the limit is 39": spmv([share("spmv_readrows.taskIn", 32)], rows=(16, 2)),
    "outputs of different kernels": spmv([share("spmv_gather.readSingle32Out spmv_reduce.argOut", 2)]),
    "needs lanes >= 2": spmv([share("spmv_gather.readStream32In spmv_reduce.readSingle32In", 1)]),
    "no output 'argOut' to return credits": spmv([share("spmv_gather.readStream32In", 2, creditReturnPort="argOut")]),
}

def check_good(item, out):
    name, descriptor = item
    folder = out / name
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / f"{name}.json"
    path.write_text(json.dumps(descriptor, indent=1))
    test = HERE / "tests" / name.split("_")[0]
    build = subprocess.run([sys.executable, HERE / "build.py", path, test / "kernels", test / "main.cpp", folder], capture_output=True, text=True)
    if build.returncode:
        return name, "BUILD FAILED\n" + (build.stdout + build.stderr)[-1500:]
    def simulate(seed):
        r = subprocess.run([folder / "simulate", "--seed", str(seed), "--busy", str(7 * (seed - 1))], capture_output=True, text=True, timeout=600)
        (folder / f"seed{seed}.log").write_text(r.stdout + r.stderr)
        problem = re.search(r"SIM FAILED.*|Assertion failed.*|TEST FAILED", r.stdout + r.stderr)
        return None if r.returncode == 0 and "TEST PASSED" in r.stdout and not problem else f"seed {seed}: {problem[0] if problem else 'no result'}"
    with ThreadPoolExecutor(4) as pool:
        problems = [p for p in pool.map(simulate, range(1, 5)) if p]
    return name, "; ".join(problems) or "ok"

def check_bad(item, out):
    message, descriptor = item
    path = out / (re.sub(r"\W+", "_", message) + ".json")
    path.write_text(json.dumps(descriptor))
    command = ["-k", "-r", "6", "-o", str(out / "bad"), str(path)]
    cp = os.environ.get("HARDCILK_CLASSPATH")
    command = ["java", "-Xmx3g", "-cp", cp, "HardCilk.HardCilkEmitter", *command] if cp else ["sbt", "runMain HardCilk.HardCilkEmitter " + " ".join(command)]
    r = subprocess.run(command, cwd=HERE.parent, capture_output=True, text=True)
    return f"rejects: {message}", "ok" if message in r.stdout + r.stderr and r.returncode else "NOT REJECTED\n" + (r.stdout + r.stderr)[-500:]

def main():
    p = argparse.ArgumentParser()
    p.add_argument("filter", nargs="?", default=""); p.add_argument("--jobs", type=int, default=4); p.add_argument("--out", type=Path)
    args = p.parse_args()
    out = args.out or Path(tempfile.mkdtemp(prefix="aie_sim_"))
    out.mkdir(parents=True, exist_ok=True)
    failed = 0
    with ThreadPoolExecutor(args.jobs) as pool:
        work = [pool.submit(check, item, out) for check, cases in ((check_good, GOOD), (check_bad, BAD)) for item in cases.items() if args.filter in item[0]]
        for w in work:
            name, result = w.result()
            failed += result != "ok"
            print(f"{name:45s} {result}", flush=True)
    print(f"{len(work) - failed} of {len(work)} passed; logs in {out}")
    sys.exit(failed != 0)

if __name__ == "__main__":
    main()
