#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Stage the face unlock dependencies under build/face for the plain Java APK build."""

import argparse
import hashlib
import shutil
import tempfile
import time
import urllib.request
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path


OUTPUT = Path(__file__).resolve().parents[1] / "build" / "face"
ZOO = "opencv/opencv_zoo/48b10fa505aeb51fbd127fc60a5c660040e823b7/models/"
MODELS = "https://media.githubusercontent.com/media/" + ZOO
RAW = "https://raw.githubusercontent.com/"
CV = RAW + "opencv/opencv/4.12.0/"
LLVM = RAW + "llvm/llvm-project/llvmorg-18.1.8/"
AAR = "opencv-4.12.0.aar"
DETECT = "face_detection_yunet_2023mar.onnx"
RECOGNIZE = "face_recognition_sface_2021dec.onnx"
NOTICES = "opencv-4.12.0-notices.zip"
# The AAR omits the SDK's third-party notices. Fetch the ZIP tail starting at
# sdk/etc/licenses, including the central directory, instead of a second full SDK.
NOTICE_RANGE = "bytes=312031760-313726901"

# The AAR digest is published by Maven Central. The FP32 model digests are
# the SHA-256 object IDs in the pinned OpenCV Zoo Git LFS pointers.
FILES = {
    AAR: ("https://repo.maven.apache.org/maven2/org/opencv/opencv/4.12.0/" + AAR,
          "f71846a313388d9da667a59be1e921669fcf792d1ba264b3898253ca789bc3f0"),
    DETECT: (MODELS + "face_detection_yunet/" + DETECT,
             "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4"),
    RECOGNIZE: (MODELS + "face_recognition_sface/" + RECOGNIZE,
                "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79"),
    "OpenCV-LICENSE.txt": (CV + "LICENSE",
                           "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
    "YuNet-LICENSE.txt": (RAW + ZOO + "face_detection_yunet/LICENSE",
                          "c83b8120c50ccbd4c4f96edf53141bdd566ebb8f8e9227e415326aa1b1aba958"),
    "SFace-LICENSE.txt": (RAW + ZOO + "face_recognition_sface/LICENSE",
                          "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
    NOTICES: ("https://github.com/opencv/opencv/releases/download/4.12.0/opencv-4.12.0-android-sdk.zip",
              "0802b2b845f3d0d45c8666487685a586477ad922e4a30b2225a8b6f53b25a34e"),
    "webp-COPYING.txt": (CV + "3rdparty/libwebp/COPYING",
                         "5aec868f669e384a22372a4e8a1a6cd7d44c64cd451f960ca69cc170d1e13acf"),
    "carotene-license": (CV + "hal/carotene/include/carotene/functions.hpp",
                         "3371c34f2ef4a3a19570828aa2dc2bfd2c1bba573225edbff6d14853d5522d0c"),
    # The three license texts also appear verbatim in NDK r27c NOTICE.toolchain.
    "libcxx-LICENSE.txt": (LLVM + "libcxx/LICENSE.TXT",
                           "539dd7aed86e8a4f12cbdd0e6c50c189c7d74847e4fecc64ce2c6ee3a01da38b"),
    "libcxxabi-LICENSE.txt": (LLVM + "libcxxabi/LICENSE.TXT",
                              "e2b35be49f7284a45b7baca8fc7b3ab7440e7902392b2528a457816b5bb2a15c"),
    "compiler-rt-LICENSE.txt": (LLVM + "compiler-rt/LICENSE.TXT",
                                "1a8f1058753f1ba890de984e48f0242a3a5c29a6a8f2ed9fd813f36985387e8d"),
}


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch(cache, name, offline):
    url, expected = FILES[name]
    dest = cache / name
    if dest.is_file() and sha256(dest) == expected:
        return
    if offline:
        raise ValueError(f"missing or invalid {dest} in offline mode")
    request = urllib.request.Request(url)
    if name == NOTICES:
        request.add_header("Range", NOTICE_RANGE)
    print(f"Fetching {name}", flush=True)
    for attempt in range(3):
        with tempfile.TemporaryDirectory(dir=cache) as folder:
            part = Path(folder) / name
            try:
                with urllib.request.urlopen(request, timeout=90) as response, part.open("wb") as output:
                    if name == NOTICES and response.status != 206:
                        raise ValueError(f"{url} did not serve the SDK notice range")
                    shutil.copyfileobj(response, output, 1024 * 1024)
            except OSError:
                if attempt == 2:
                    raise
                time.sleep(2 ** attempt)
                continue
            if sha256(part) != expected:
                raise ValueError(f"SHA-256 mismatch for {name} from {url}")
            part.replace(dest)
            return


def notices(cache, licenses):
    for name in FILES:
        if name.endswith(".txt"):
            shutil.copyfile(cache / name, licenses / name)
    # Only the license comment from NVIDIA's Carotene HAL header is distributed.
    header = (cache / "carotene-license").read_bytes()
    (licenses / "carotene-LICENSE.txt").write_bytes(header[:header.index(b"*/") + 2] + b"\n")
    with zipfile.ZipFile(cache / NOTICES) as sdk, (licenses / "OpenCV-third-party.txt").open("wb") as out:
        out.write(b"This software is based in part on the work of the Independent JPEG Group.\n"
                  b"KleidiCV 0.5.0, Copyright 2023-2025 Arm Limited and/or its affiliates.\n"
                  b"Licensed under Apache-2.0. See OpenCV-LICENSE.txt.\n")
        for path in sdk.namelist():
            if not path.startswith("OpenCV-android-sdk/sdk/etc/licenses/") or path.endswith("/"):
                continue
            name = path.rsplit("/", 1)[1]
            # IPP is x86-only. ITT is dual licensed, distributed here under BSD-3-Clause.
            if name.startswith(("ippicv-", "ippiw-", "ittnotify-GPL-")):
                continue
            out.write(f"\n== {name}\n".encode() + sdk.read(path) + b"\n")
    with (licenses / "SOURCES.txt").open("w", encoding="utf-8", newline="\n") as out:
        out.write("OpenCV 4.12.0 for Android, Apache-2.0, with the bundled arm64 NDK r27c C++ runtime\n"
                  "https://github.com/opencv/opencv/tree/4.12.0\n"
                  "detect.onnx = YuNet 2023mar, MIT\nrecognize.onnx = SFace 2021dec, Apache-2.0\n")
        for name, (url, digest) in FILES.items():
            label = name + (" " + NOTICE_RANGE if name == NOTICES else "")
            out.write(f"\n{label}\n{url}\nSHA-256 {digest}\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="require verified files in build/face/cache")
    args = parser.parse_args()
    cache = OUTPUT / "cache"
    cache.mkdir(parents=True, exist_ok=True)
    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(lambda name: fetch(cache, name, args.offline), FILES))
    abi = "arm64-v8a"
    lib = OUTPUT / "lib" / abi
    face = OUTPUT / "assets" / "face"
    licenses = face / "licenses"
    lib.mkdir(parents=True, exist_ok=True)
    licenses.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(cache / AAR) as aar:
        (OUTPUT / "opencv.jar").write_bytes(aar.read("classes.jar"))
        for name in ("libopencv_java4.so", "libc++_shared.so"):
            (lib / name).write_bytes(aar.read(f"jni/{abi}/{name}"))
    shutil.copyfile(cache / DETECT, face / "detect.onnx")
    shutil.copyfile(cache / RECOGNIZE, face / "recognize.onnx")
    notices(cache, licenses)
    print(f"Prepared OpenCV 4.12.0, YuNet and SFace in {OUTPUT}")


if __name__ == "__main__":
    main()
