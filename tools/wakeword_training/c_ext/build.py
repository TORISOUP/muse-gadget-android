"""Build upstream's host runner without invoking any SDK scripts."""

import re
import subprocess
import tarfile
import urllib.request
import zipfile
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from pathlib import Path

ET = "2a00808457ac01c592030c1b1a62be8fa68c1fd9"
DEPS = {
    (
        "pytorch/executorch",
        "1.6.0-dev.20261112",
    ): "7885747a7a47fe81b72f52b52884c122439a3304b117d0774dc05af3e03ba312",
    ("espressif/esp-nn", "1.5.0"): "50bdc2b89b54c1fae5d308a5961bb7a261453bbcc4e384ff1c696dea7514e1ce",
    (
        "esphome/esp-micro-speech-features",
        "1.2.3",
    ): "052a8f32e7a82f49593bfdc067638a8cee6542443726d1a7e5b01b3bd9d67eac",
}


def fetch(path, url, digest):
    if not path.is_file():
        tmp = path.with_suffix(".part")
        urllib.request.urlretrieve(url, tmp)
        tmp.replace(path)
    if sha256(path.read_bytes()).hexdigest() != digest:
        raise ValueError(f"SHA-256 mismatch: {path}")
    return path


def build(ww, work):
    work.mkdir(parents=True, exist_ok=True)
    archive = fetch(
        work / "et.tgz",
        f"https://codeload.github.com/pytorch/executorch/tar.gz/{ET}",
        "cc3dd9611bfffe20a62e01ebd52c04df7f6c7c8d3b3a5c2b298ac7c845349906",
    )
    with tarfile.open(archive) as tf:
        tf.extractall(work, filter="data")
    source = work / f"executorch-{ET}"
    for name in ("program.fbs", "scalar_type.fbs"):
        (source / "exir/_serialize" / name).write_bytes((source / "schema" / name).read_bytes())
    deps = work / "deps"
    for (name, version), digest in DEPS.items():
        filename = f"{name.replace('/', '__')}-v{version}.zip"
        url = f"https://components-file.espressif.com/components/{name}/{version}/{filename}"
        with zipfile.ZipFile(fetch(work / filename, url, digest)) as z:
            z.extractall(deps / name.split("/")[1])
    et, nn, mf = (deps / name.split("/")[1] for name, _ in DEPS)
    model = ww / "models/hey_muse.pte"
    if (
        sha256(model.read_bytes()).hexdigest()
        != "ad31331ef5d1782b60952df634c32a4c065492a8c635b240982bb681b6b95cbc"
    ):
        raise ValueError("Unexpected upstream model")
    asm = work / "model.S"
    asm.write_text(
        (ww / "hey_muse_pte.S.in")
        .read_text()
        .replace("@HEY_MUSE_PTE_PATH@", str(model.resolve()))
        .replace("@HEY_MUSE_PTE_LEN@", str(model.stat().st_size))
    )
    cmake = (et / "et_generated.cmake").read_text()
    sources = [
        asm,
        ww / "ww_frontend.c",
        ww / "ww_detector.c",
        ww / "ww_runner_espnn.cpp",
        ww / "host/et_pal.cpp",
        Path(__file__).with_name("bridge.c"),
        *(mf / "src").glob("*.c"),
        *(nn / "src").glob("*/*_ansi.c"),
        nn / "src/convolution/esp_nn_conv_opt.c",
        nn / "src/convolution/esp_nn_depthwise_conv_opt.c",
        nn / "src/softmax/esp_nn_softmax_opt.c",
        nn / "src/common/esp_nn_multicore.c",
    ]
    for group in ("ET_CORE_SRCS", "ET_ESPNN_SRCS"):
        section = re.search(rf"set\({group}\s+(.*?)\)", cmake, re.DOTALL)[1]
        sources.extend(et / f for f in re.findall(r'"(src/[^"]+)"', section))
    includes = [
        ww,
        ww / "host",
        ww / "include",
        et / "include",
        et / "priv_include",
        nn / "include",
        nn / "src/common",
        mf / "include",
        mf / "src",
    ]

    def compile_one(src):
        obj = work / (sha256(str(src).encode()).hexdigest()[:16] + ".o")
        flags = ["g++", "-std=c++17", "-fno-rtti", "-fno-exceptions"] if src.suffix == ".cpp" else ["gcc"]
        subprocess.run(
            [
                *flags,
                "-O2",
                "-fPIC",
                "-ffp-contract=off",
                "-DNDEBUG",
                "-DCONFIG_NN_OPTIMIZED=1",
                "-DC10_USING_CUSTOM_GENERATED_MACROS",
                "-DET_USE_BUILTIN_FUNCTION_NAME=0",
                "-DFLATBUFFERS_MAX_ALIGNMENT=1024",
                "-DET_ENABLE_PROGRAM_VERIFICATION=1",
                "-DET_LOG_ENABLED=0",
                "-DET_MIN_LOG_LEVEL=Error",
                *[f"-I{p}" for p in includes],
                "-c",
                src,
                "-o",
                obj,
            ],
            check=True,
        )
        return obj

    with ThreadPoolExecutor(6) as pool:
        subprocess.run(
            [
                "g++",
                "-shared",
                "-Wl,-z,defs",
                *pool.map(compile_one, sources),
                "-o",
                work / "libmuse_wakeword.so",
            ],
            check=True,
        )


if __name__ == "__main__":
    import sys

    build(*map(Path, sys.argv[1:]))
