"""Bind the pinned Android Java JNI library to Sherpa's matching C API."""
import argparse
import struct
import subprocess
from pathlib import Path


# A patch release leaves the versioned C API table unchanged, but Android's
# dynamic linker still requires the exact ELF version of the imported symbols.
ORIGINAL = "VERS_1.28.0"
SHERPA = "VERS_1.28.2"
API_SYMBOLS = {
    "OrtGetApiBase",
    "OrtSessionOptionsAppendExecutionProvider_CPU",
    "OrtSessionOptionsAppendExecutionProvider_Nnapi",
}


def elf_hash(name):
    value = 0
    for byte in name:
        value = (value << 4) + byte
        high = value & 0xF0000000
        value = (value ^ (high >> 24)) & ~high
    return struct.pack("<I", value)


def require_api_symbols(path, version):
    symbols = subprocess.check_output(["readelf", "--dyn-syms", "--wide", path], text=True)
    imports = {row.split()[7] for row in symbols.splitlines() if " UND " in row and "@VERS_" in row}
    if imports != {f"{name}@{version}" for name in API_SYMBOLS}:
        raise ValueError(f"{path}: unexpected versioned symbols {imports}")


def bind(path):
    require_api_symbols(path, ORIGINAL)
    raw = path.read_bytes()
    old, new = ORIGINAL.encode("ascii"), SHERPA.encode("ascii")
    # The pinned ELF groups all ORT imports under one version requirement,
    # which stores both the version string and its SysV hash.
    if raw[:4] != b"\x7fELF" or raw[5] != 1 or len(old) != len(new):
        raise ValueError(f"{path}: unsupported ELF")
    if raw.count(old + b"\0") != 1 or raw.count(elf_hash(old)) != 1:
        raise ValueError(f"{path}: ambiguous version requirement")
    path.write_bytes(raw.replace(old + b"\0", new + b"\0").replace(elf_hash(old), elf_hash(new)))
    require_api_symbols(path, SHERPA)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("jni_directory", type=Path)
    paths = sorted(parser.parse_args().jni_directory.glob("*/libonnxruntime4j_jni.so"))
    if len(paths) != 4:
        raise ValueError("The pinned AAR should contain four Android ABIs")
    for library in paths:
        bind(library)
