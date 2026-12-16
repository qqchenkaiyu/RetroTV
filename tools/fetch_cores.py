# -*- coding: utf-8 -*-
"""
下载 RetroTV 需要的 libretro 预编译核心到 app/src/main/jniLibs/<abi>/。

用法：
    python tools/fetch_cores.py                 # 下载全部 ABI（arm64-v8a / armeabi-v7a / x86_64）
    python tools/fetch_cores.py arm64-v8a       # 只下载指定 ABI
    python tools/fetch_cores.py --list          # 只列出将要下载的地址

来源：https://buildbot.libretro.com/nightly/android/latest/<abi>/<core>_libretro_android.so.zip
核心许可：mGBA(MPL-2.0)、Gambatte(GPLv2)、FBNeo(非商用)、FCEUmm(GPLv2)、Snes9x(非商用/自由软件)
"""
import os
import sys
import urllib.request
import zipfile
import io

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JNI = os.path.join(ROOT, "app", "src", "main", "jniLibs")
BASE = "https://buildbot.libretro.com/nightly/android/latest"
ALL_ABIS = ["arm64-v8a", "armeabi-v7a", "x86_64"]
CORES = {
    "mgba": "mGBA (GBA)",
    "gambatte": "Gambatte (GBC/GB)",
    "fbneo": "FinalBurn Neo (街机)",
    "fceumm": "FCEUmm (FC/NES)",
    "snes9x": "Snes9x (SFC/SNES)",
    "genesis_plus_gx": "Genesis Plus GX (MD/Genesis)",
}


def url_of(abi, core):
    return f"{BASE}/{abi}/{core}_libretro_android.so.zip"


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if "--list" in sys.argv:
        for abi in (args or ALL_ABIS):
            for core in CORES:
                print(url_of(abi, core))
        return

    abis = args or ALL_ABIS
    ok = 0
    fail = []
    for abi in abis:
        out_dir = os.path.join(JNI, abi)
        os.makedirs(out_dir, exist_ok=True)
        for core, label in CORES.items():
            dst = os.path.join(out_dir, f"libretro_{core}.so")
            if os.path.exists(dst) and os.path.getsize(dst) > 0:
                print(f"[skip] {abi} {core} 已存在 ({os.path.getsize(dst)} bytes)")
                ok += 1
                continue
            print(f"[get ] {abi} {core} <- {url_of(abi, core)}", flush=True)
            try:
                req = urllib.request.Request(url_of(abi, core), headers={"User-Agent": "RetroTV-fetch/1.0"})
                data = urllib.request.urlopen(req, timeout=120).read()
                zf = zipfile.ZipFile(io.BytesIO(data))
                so_names = [n for n in zf.namelist() if n.endswith(".so")]
                if not so_names:
                    raise RuntimeError("zip 中没有 .so 文件")
                with open(dst, "wb") as f:
                    f.write(zf.read(so_names[0]))
                print(f"[ ok ] {abi} {core} -> {dst} ({os.path.getsize(dst)} bytes)")
                ok += 1
            except Exception as e:  # noqa: BLE001
                fail.append((abi, core, str(e)))
                print(f"[FAIL] {abi} {core}: {e}")
    print(f"\n完成：成功 {ok}，失败 {len(fail)}")
    for abi, core, err in fail:
        print(f"  - {abi}/{core}: {err}")
    if fail:
        sys.exit(1)


if __name__ == "__main__":
    main()
