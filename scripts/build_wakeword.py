#!/usr/bin/env python3
"""Build libmuse_wakeword.so (with JNI bridge) and ww-run for Android armeabi-v7a using NDK."""

from __future__ import annotations

import argparse
import concurrent.futures
import glob
import hashlib
import json
import os
import platform
import re
import shutil
import subprocess
import tempfile
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SDK_REPO = Path(os.environ.get("MUSE_SDK_DIR", ROOT / ".cache" / "muse-gadget-sdk")).resolve()
WW_DIR = SDK_REPO / "esp32" / "components" / "muse_wakeword"
LINUX_WW_DIR = SDK_REPO / "linux" / "wakeword"
JNI_SRC = ROOT / "native" / "wakeword" / "muse_wakeword_jni.c"
DEPS_DIR = ROOT / "downloads" / "wakeword-deps"
OUT_JNILIBS = ROOT / "app" / "src" / "main" / "jniLibs" / "armeabi-v7a"
OUT_TOOLS = ROOT / "downloads" / "wakeword-android-build"

REGISTRY = "https://components-file.espressif.com/components"
ARCHIVES = [
    (
        "pytorch/executorch",
        "1.6.0-dev.20261112",
        "pytorch__executorch-v1.6.0-dev.20261112.zip",
        "7885747a7a47fe81b72f52b52884c122439a3304b117d0774dc05af3e03ba312",
    ),
    (
        "espressif/esp-nn",
        "1.5.0",
        "espressif__esp-nn-v1.5.0.zip",
        "50bdc2b89b54c1fae5d308a5961bb7a261453bbcc4e384ff1c696dea7514e1ce",
    ),
    (
        "esphome/esp-micro-speech-features",
        "1.2.3",
        "esphome__esp-micro-speech-features-v1.2.3.zip",
        "052a8f32e7a82f49593bfdc067638a8cee6542443726d1a7e5b01b3bd9d67eac",
    ),
]


def find_ndk_bin() -> Path:
    exe_suffix = ".exe" if os.name == "nt" else ""
    host_candidates = {
        "windows": ["windows-x86_64"],
        "linux": ["linux-x86_64"],
        "darwin": ["darwin-x86_64", "darwin-aarch64"],
    }.get(platform.system().lower(), ["linux-x86_64", "darwin-x86_64", "windows-x86_64"])

    ndk_roots: list[Path] = []
    for env_key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
        val = os.environ.get(env_key)
        if val:
            ndk_roots.append(Path(val))

    sdk_candidates: list[Path] = []
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key)
        if val:
            sdk_candidates.append(Path(val))
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        sdk_candidates.append(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk")
    home = Path.home()
    sdk_candidates.extend([home / "Android" / "Sdk", home / "Library" / "Android" / "sdk"])

    for sdk in sdk_candidates:
        ndk_dir = sdk / "ndk"
        if ndk_dir.is_dir():
            ndk_roots.extend(sorted((p for p in ndk_dir.iterdir() if p.is_dir()), reverse=True))

    for ndk in ndk_roots:
        for host in host_candidates:
            bin_dir = ndk / "toolchains" / "llvm" / "prebuilt" / host / "bin"
            if (bin_dir / f"clang{exe_suffix}").is_file():
                return bin_dir

    raise RuntimeError(
        "Android NDK not found. Set ANDROID_NDK_HOME or ANDROID_SDK_ROOT, "
        "or install Android NDK under the standard Android SDK directory."
    )


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1048576), b""):
            h.update(chunk)
    return h.hexdigest().lower()


def fetch_and_unpack(src_root: Path) -> tuple[Path, Path, Path]:
    DEPS_DIR.mkdir(parents=True, exist_ok=True)
    dirs = {}
    for name, version, filename, expected_sha in ARCHIVES:
        archive = DEPS_DIR / filename
        if not archive.is_file() or sha256_file(archive) != expected_sha:
            url = f"{REGISTRY}/{name}/{version}/{filename}"
            print(f"Downloading {name} {version} ...", flush=True)
            tmp = archive.with_suffix(".part")
            urllib.request.urlretrieve(url, tmp)
            actual = sha256_file(tmp)
            if actual != expected_sha:
                tmp.unlink(missing_ok=True)
                raise RuntimeError(f"SHA-256 mismatch for {filename}: {actual} != {expected_sha}")
            tmp.replace(archive)
        short = name.split("/", 1)[1]
        dest = src_root / short
        dest.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(archive) as zf:
            zf.extractall(dest)
        dirs[short] = dest
    return dirs["executorch"], dirs["esp-nn"], dirs["esp-micro-speech-features"]


def parse_cmake_list(cmake_text: str, var_name: str) -> list[str]:
    m = re.search(rf"set\({re.escape(var_name)}\s+(.*?)\)", cmake_text, re.S)
    if not m:
        raise RuntimeError(f"Could not find {var_name} in et_generated.cmake")
    return re.findall(r'"(src/[^"]+)"', m.group(1))


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--commit", default=None, help="Override upstream SDK commit to build against")
    args = ap.parse_args()

    if not WW_DIR.is_dir() or not LINUX_WW_DIR.is_dir():
        raise RuntimeError(
            f"muse-gadget-sdk not found at {SDK_REPO}. "
            "Run mise run verify-interop first."
        )

    cfg = json.loads((ROOT / "upstream/muse-gadget-sdk.json").read_text(encoding="utf-8"))
    expected = args.commit or os.environ.get("MUSE_SDK_COMMIT") or cfg["baselineCommit"]
    head = subprocess.check_output(["git", "-C", str(SDK_REPO), "rev-parse", "HEAD"], text=True).strip()
    if head != expected:
        raise RuntimeError(
            f"SDK is at {head}, expected {expected}. "
            f"Run verify_interop.py --commit {expected} (or mise run verify-interop) first."
        )
    dirty = subprocess.check_output(
        ["git", "-C", str(SDK_REPO), "status", "--porcelain"],
        text=True,
        encoding="utf-8",
    ).strip()
    if dirty:
        raise RuntimeError(f"SDK working tree at {SDK_REPO} has uncommitted changes:\n{dirty}")

    ndk_bin = find_ndk_bin()
    exe_suffix = ".exe" if os.name == "nt" else ""
    cc = str(ndk_bin / f"clang{exe_suffix}")
    cxx = str(ndk_bin / f"clang++{exe_suffix}")
    strip = str(ndk_bin / f"llvm-strip{exe_suffix}")
    target_flag = "--target=armv7a-linux-androideabi28"
    print(f"Using NDK toolchain: {ndk_bin}", flush=True)

    OUT_JNILIBS.mkdir(parents=True, exist_ok=True)
    OUT_TOOLS.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="ww-ndk-") as work_str:
        work = Path(work_str).resolve()
        src_dir = work / "src"
        obj_dir = work / "obj"
        src_dir.mkdir()
        obj_dir.mkdir()

        et_dir, nn_dir, mf_dir = fetch_and_unpack(src_dir)
        cmake_text = (et_dir / "et_generated.cmake").read_text(encoding="utf-8")
        et_core = parse_cmake_list(cmake_text, "ET_CORE_SRCS")
        et_espnn = parse_cmake_list(cmake_text, "ET_ESPNN_SRCS")
        assert len(et_core) > 10 and len(et_espnn) == 3

        common_flags = [
            target_flag,
            "-O2",
            "-fPIC",
            "-march=armv7-a",
            "-mfpu=neon",
            "-mfloat-abi=softfp",
            "-ffunction-sections",
            "-fdata-sections",
            f"-ffile-prefix-map={src_dir}=deps",
            f"-ffile-prefix-map={work}=build",
            f"-ffile-prefix-map={SDK_REPO}=muse-gadget-sdk",
            f"-ffile-prefix-map={ROOT}=.",
            f"-ffile-prefix-map={src_dir.as_posix()}=deps",
            f"-ffile-prefix-map={work.as_posix()}=build",
            f"-ffile-prefix-map={SDK_REPO.as_posix()}=muse-gadget-sdk",
            f"-ffile-prefix-map={ROOT.as_posix()}=.",
            "-DNDEBUG",
            "-w",
        ]
        et_defs = [
            "-DC10_USING_CUSTOM_GENERATED_MACROS",
            "-DET_USE_BUILTIN_FUNCTION_NAME=0",
            "-DFLATBUFFERS_MAX_ALIGNMENT=1024",
            "-DET_ENABLE_PROGRAM_VERIFICATION=1",
            "-DET_LOG_ENABLED=0",
            "-DET_MIN_LOG_LEVEL=Error",
        ]
        cxx_flags = ["-std=c++17", "-fno-exceptions", "-fno-rtti", "-fno-threadsafe-statics"]
        inc_et = [f"-I{et_dir / 'include'}", f"-I{et_dir / 'priv_include'}"]
        inc_nn = [f"-I{nn_dir / 'include'}", f"-I{nn_dir / 'src' / 'common'}"]
        inc_mf = [f"-I{mf_dir / 'include'}"]

        jobs: list[tuple[list[str], Path]] = []

        def add_job(compiler: str, src_path: Path, extra: list[str], is_cxx: bool = False) -> None:
            digest = hashlib.sha256(str(src_path).encode()).hexdigest()[:12]
            obj_path = obj_dir / f"{digest}-{src_path.name}.o"
            cmd = [compiler, *common_flags]
            if is_cxx:
                cmd.extend(cxx_flags)
            elif src_path.suffix.lower() != ".s":
                cmd.append("-std=c11")
            cmd.extend([*extra, "-c", str(src_path), "-o", str(obj_path)])
            jobs.append((cmd, obj_path))

        for rel in [*et_core, *et_espnn]:
            add_job(cxx, et_dir / rel, [f"-I{WW_DIR / 'host'}", *inc_et, *inc_nn, *et_defs], is_cxx=True)
        add_job(cxx, WW_DIR / "host" / "et_pal.cpp", [*inc_et, *et_defs], is_cxx=True)

        nn_sources = [
            *[Path(p) for p in glob.glob(str(nn_dir / "src" / "*" / "*_ansi.c"))],
            nn_dir / "src" / "convolution" / "esp_nn_conv_opt.c",
            nn_dir / "src" / "convolution" / "esp_nn_depthwise_conv_opt.c",
            nn_dir / "src" / "softmax" / "esp_nn_softmax_opt.c",
            nn_dir / "src" / "common" / "esp_nn_multicore.c",
        ]
        for s in nn_sources:
            add_job(cc, s, [f"-I{WW_DIR / 'host'}", *inc_nn, "-DCONFIG_NN_OPTIMIZED=1"])

        for s in sorted((mf_dir / "src").glob("*.c")):
            add_job(cc, s, [*inc_mf, f"-I{mf_dir / 'src'}"])

        add_job(cc, WW_DIR / "ww_frontend.c", [f"-I{WW_DIR}", f"-I{WW_DIR / 'include'}", *inc_mf, "-ffp-contract=off"])
        add_job(cc, WW_DIR / "ww_detector.c", [f"-I{WW_DIR}", f"-I{WW_DIR / 'include'}"])
        add_job(cxx, WW_DIR / "ww_runner_espnn.cpp", [f"-I{WW_DIR}", f"-I{WW_DIR / 'include'}", *inc_et, *et_defs], is_cxx=True)
        add_job(cc, LINUX_WW_DIR / "ww_resample.c", ["-ffp-contract=off"])
        add_job(cc, JNI_SRC, [f"-I{WW_DIR / 'include'}"])

        pte = WW_DIR / "models" / "hey_muse.pte"
        pte_posix = pte.as_posix()
        pte_asm = (WW_DIR / "hey_muse_pte.S.in").read_text(encoding="utf-8")
        pte_asm = pte_asm.replace("@HEY_MUSE_PTE_PATH@", pte_posix).replace("@HEY_MUSE_PTE_LEN@", str(pte.stat().st_size))
        pte_s = obj_dir / "hey_muse_pte.S"
        pte_s.write_text(pte_asm, encoding="utf-8")
        add_job(cc, pte_s, [])

        print(f"Compiling {len(jobs)} translation units for armeabi-v7a ...", flush=True)

        def run_one(cmd: list[str]) -> None:
            res = subprocess.run(cmd, capture_output=True, text=True)
            if res.returncode != 0:
                raise RuntimeError(f"Compile failed:\nCMD: {' '.join(cmd)}\nSTDERR:\n{res.stderr}")

        with concurrent.futures.ThreadPoolExecutor(max_workers=min(12, os.cpu_count() or 4)) as pool:
            list(pool.map(lambda j: run_one(j[0]), jobs))

        objs = [str(j[1]) for j in jobs]
        exports_map = obj_dir / "exports.map"
        exports_map.write_text(
            "{\n"
            "  global:\n"
            "    Java_jp_nuits_echomuse_wakeword_MuseWakeWordNative_*;\n"
            "  local: *;\n"
            "};\n",
            encoding="utf-8",
        )
        cli_exports_map = obj_dir / "cli_exports.map"
        cli_exports_map.write_text(
            "{\n"
            "  global:\n"
            "    ww_runner_create; ww_runner_destroy; ww_runner_reset; ww_runner_feed;\n"
            "    ww_runner_set_listening; ww_runner_set_suppressed; ww_runner_ok;\n"
            "    ww_runner_set_score_hook; muse_ww_resampler_create; muse_ww_resampler_destroy;\n"
            "    muse_ww_resampler_reset; muse_ww_resampler_feed;\n"
            "    Java_jp_nuits_echomuse_wakeword_MuseWakeWordNative_*;\n"
            "  local: *;\n"
            "};\n",
            encoding="utf-8",
        )

        rsp_file = obj_dir / "objs.rsp"
        rsp_file.write_text("\n".join(Path(o).as_posix() for o in objs) + "\n", encoding="utf-8")

        def link_so(out_path: Path, version_script: Path) -> None:
            link_cmd = [
                cxx,
                target_flag,
                "-shared",
                "-static-libstdc++",
                "-o",
                str(out_path),
                f"@{rsp_file}",
                "-Wl,--gc-sections",
                "-Wl,-O1",
                f"-Wl,--version-script={version_script}",
                "-Wl,-z,defs",
                "-Wl,-z,noexecstack",
                "-Wl,-z,relro,-z,now",
                "-lm",
                "-llog",
            ]
            res = subprocess.run(link_cmd, capture_output=True, text=True)
            if res.returncode != 0:
                raise RuntimeError(f"Link failed:\n{res.stderr}")
            subprocess.run([strip, "--strip-unneeded", str(out_path)], check=True)

        so_out = OUT_JNILIBS / "libmuse_wakeword.so"
        link_so(so_out, exports_map)
        cli_so_out = OUT_TOOLS / "libmuse_wakeword.so"
        link_so(cli_so_out, cli_exports_map)

        ww_run_out = OUT_TOOLS / "ww-run"
        cli_cmd = [
            cc,
            target_flag,
            "-O2",
            "-std=c11",
            "-fPIE",
            "-pie",
            f"-I{WW_DIR / 'include'}",
            str(LINUX_WW_DIR / "tools" / "ww_run.c"),
            "-o",
            str(ww_run_out),
            f"-L{OUT_TOOLS}",
            "-lmuse_wakeword",
            "-lm",
        ]
        res = subprocess.run(cli_cmd, capture_output=True, text=True)
        if res.returncode != 0:
            raise RuntimeError(f"ww-run build failed:\n{res.stderr}")
        subprocess.run([strip, "--strip-unneeded", str(ww_run_out)], check=True)

    print(f"SUCCESS: {so_out} ({so_out.stat().st_size:,} bytes)")
    print(f"SUCCESS: {ww_run_out} ({ww_run_out.stat().st_size:,} bytes)")


if __name__ == "__main__":
    main()
