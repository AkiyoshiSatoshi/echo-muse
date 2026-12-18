#!/usr/bin/env python3
"""Cross-compile official Xiph libopus 1.5.2 + JNI bridge for Android armeabi-v7a."""
from __future__ import annotations

import hashlib
import os
import platform
import subprocess
import tarfile
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DOWNLOADS = ROOT / "downloads"
OPUS_VERSION = "1.5.2"
OPUS_URL = f"https://downloads.xiph.org/releases/opus/opus-{OPUS_VERSION}.tar.gz"
OPUS_SHA256 = "65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1"
OPUS_TARBALL = DOWNLOADS / f"opus-{OPUS_VERSION}.tar.gz"
OPUS_SRC = DOWNLOADS / f"opus-{OPUS_VERSION}"
BUILD_DIR = DOWNLOADS / "opus-build-armeabi-v7a"
OUT_SO = ROOT / "app" / "src" / "main" / "jniLibs" / "armeabi-v7a" / "libmuse_opus.so"
JNI_SRC = ROOT / "native" / "opus" / "muse_opus_jni.c"


def find_ndk_toolchain() -> tuple[Path, Path]:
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
            prebuilt = ndk / "toolchains" / "llvm" / "prebuilt" / host
            clang = prebuilt / "bin" / f"clang{exe_suffix}"
            sysroot = prebuilt / "sysroot"
            if clang.is_file() and sysroot.is_dir():
                return prebuilt / "bin", sysroot

    raise RuntimeError(
        "Android NDK not found. Set ANDROID_NDK_HOME or ANDROID_SDK_ROOT, "
        "or install Android NDK under the standard Android SDK directory."
    )


def ensure_opus_source() -> None:
    DOWNLOADS.mkdir(parents=True, exist_ok=True)
    if not OPUS_TARBALL.is_file():
        print(f"Downloading {OPUS_URL} ...")
        tmp = OPUS_TARBALL.with_suffix(".part")
        urllib.request.urlretrieve(OPUS_URL, tmp)
        tmp.replace(OPUS_TARBALL)
    digest = hashlib.sha256(OPUS_TARBALL.read_bytes()).hexdigest()
    if digest != OPUS_SHA256:
        raise RuntimeError(f"SHA-256 mismatch for {OPUS_TARBALL}: got {digest}, expected {OPUS_SHA256}")
    if not (OPUS_SRC / "include" / "opus.h").is_file():
        print(f"Extracting {OPUS_TARBALL} ...")
        with tarfile.open(OPUS_TARBALL, "r:gz") as tf:
            if hasattr(tarfile, "data_filter"):
                tf.extractall(DOWNLOADS, filter="data")
            else:
                tf.extractall(DOWNLOADS)


def parse_mk_sources(mk_path: Path, var_names: list[str]) -> list[str]:
    text = mk_path.read_text(encoding="utf-8")
    lines = text.splitlines()
    result: list[str] = []
    collecting = False
    for line in lines:
        stripped = line.strip()
        if not collecting:
            for v in var_names:
                if stripped.startswith(f"{v} =") or stripped.startswith(f"{v}="):
                    collecting = True
                    rhs = stripped.split("=", 1)[1].strip()
                    cont = rhs.endswith("\\")
                    rhs = rhs.rstrip("\\").strip()
                    if rhs:
                        result.extend(rhs.split())
                    if not cont:
                        collecting = False
                    break
        else:
            cont = stripped.endswith("\\")
            rhs = stripped.rstrip("\\").strip()
            if rhs:
                result.extend(rhs.split())
            if not cont:
                collecting = False
    return [s for s in result if s.endswith(".c")]


def main() -> None:
    ensure_opus_source()
    bin_dir, sysroot = find_ndk_toolchain()
    exe_suffix = ".exe" if os.name == "nt" else ""
    clang = bin_dir / f"clang{exe_suffix}"
    strip = bin_dir / f"llvm-strip{exe_suffix}"

    celt_srcs = parse_mk_sources(OPUS_SRC / "celt_sources.mk", ["CELT_SOURCES"])
    silk_srcs = parse_mk_sources(OPUS_SRC / "silk_sources.mk", ["SILK_SOURCES", "SILK_SOURCES_FIXED"])
    opus_srcs = parse_mk_sources(OPUS_SRC / "opus_sources.mk", ["OPUS_SOURCES", "OPUS_SOURCES_FLOAT"])
    all_rel = sorted(set(celt_srcs + silk_srcs + opus_srcs))
    c_files = [OPUS_SRC / rel for rel in all_rel]
    c_files.append(JNI_SRC)

    BUILD_DIR.mkdir(parents=True, exist_ok=True)
    common_flags = [
        str(clang),
        "--target=armv7a-linux-androideabi28",
        f"--sysroot={sysroot}",
        "-march=armv7-a",
        "-mfpu=neon",
        "-mfloat-abi=softfp",
        "-fPIC",
        "-O3",
        "-ffunction-sections",
        "-fdata-sections",
        "-fvisibility=hidden",
        f"-ffile-prefix-map={OPUS_SRC}=opus",
        f"-ffile-prefix-map={ROOT}=.",
        f"-ffile-prefix-map={OPUS_SRC.as_posix()}=opus",
        f"-ffile-prefix-map={ROOT.as_posix()}=.",
        "-DNDEBUG",
        "-DOPUS_BUILD",
        "-DFIXED_POINT=1",
        "-DUSE_ALLOCA=1",
        "-DHAVE_LRINTF=1",
        "-DHAVE_LRINT=1",
        "-DVAR_ARRAYS=1",
        "-DOPUS_HAVE_RTCD=0",
        "-DENABLE_HARDENING=1",
        f"-I{OPUS_SRC / 'include'}",
        f"-I{OPUS_SRC / 'celt'}",
        f"-I{OPUS_SRC / 'silk'}",
        f"-I{OPUS_SRC / 'silk' / 'fixed'}",
        f"-I{OPUS_SRC}",
    ]

    script_mtime = Path(__file__).stat().st_mtime
    obj_files: list[Path] = []
    tasks: list[tuple[Path, Path]] = []
    for src in c_files:
        if not src.is_file():
            raise FileNotFoundError(f"Missing source: {src}")
        safe = str(src.relative_to(ROOT)).replace("\\", "_").replace("/", "_") + ".o"
        obj = BUILD_DIR / safe
        obj_files.append(obj)
        if not obj.is_file() or obj.stat().st_mtime < max(src.stat().st_mtime, script_mtime):
            tasks.append((src, obj))

    def compile_one(item: tuple[Path, Path]) -> None:
        src, obj = item
        flags = list(common_flags)
        if src == JNI_SRC:
            flags.append("-fvisibility=default")
        cmd = flags + ["-c", str(src), "-o", str(obj)]
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode != 0:
            raise RuntimeError(f"Compile failed for {src}:\n{r.stderr}")

    print(f"Compiling {len(tasks)} / {len(c_files)} C files for armeabi-v7a libmuse_opus.so ...")
    with ThreadPoolExecutor(max_workers=os.cpu_count() or 4) as ex:
        list(ex.map(compile_one, tasks))

    OUT_SO.parent.mkdir(parents=True, exist_ok=True)
    exports_map = BUILD_DIR / "exports.map"
    exports_map.write_text(
        "{\n"
        "  global:\n"
        "    Java_jp_nuits_echomuse_rtc_MuseOpusNative_*;\n"
        "  local: *;\n"
        "};\n",
        encoding="utf-8",
    )
    rsp = BUILD_DIR / "objs.rsp"
    rsp.write_text("\n".join(f'"{p.as_posix()}"' for p in obj_files), encoding="utf-8")

    link_cmd = [
        str(clang),
        "--target=armv7a-linux-androideabi28",
        f"--sysroot={sysroot}",
        "-shared",
        "-Wl,--gc-sections",
        "-Wl,-O1",
        f"-Wl,--version-script={exports_map}",
        "-Wl,-z,defs",
        "-Wl,-z,noexecstack",
        "-Wl,-z,relro,-z,now",
        f"@{rsp}",
        "-lm",
        "-o",
        str(OUT_SO),
    ]
    r = subprocess.run(link_cmd, capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(f"Link failed:\n{r.stderr}")

    subprocess.run([str(strip), "--strip-unneeded", str(OUT_SO)], check=True)
    size = OUT_SO.stat().st_size
    print(f"Built {OUT_SO} ({size:,} bytes)")


if __name__ == "__main__":
    main()
