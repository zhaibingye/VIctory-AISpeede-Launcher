# SPDX-License-Identifier: GPL-3.0-only
"""Prepare local release inputs. Python 3.10+, 7-Zip and a network connection on first use."""
import argparse
import concurrent.futures
import os
import shutil
import subprocess
import tempfile
import time
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RESOURCES = ROOT / "src/main/resources"
CACHE = ROOT / ".build-tools/offline"
DEST = ROOT / "build/offline-bundles"
WEBVIEW = "MicrosoftEdgeWebView2RuntimeInstallerX64.exe"
WEBVIEW_URL = "https://go.microsoft.com/fwlink/p/?LinkId=2124701"


def rows(name):
    for line in (RESOURCES / name).read_text("utf-8").splitlines():
        if line and not line.startswith("#"):
            yield line.split("|")


def cached_engine(url):
    # VODKA deliberately reuses vodka-win64.zip across releases.
    tag, filename = url.split("/")[-2:]
    return CACHE / tag / filename


def fetch(pair):
    path, url = pair
    if path.is_file():
        return
    path.parent.mkdir(exist_ok=True, parents=True)
    temp = path.with_suffix(path.suffix + ".part")
    for attempt in range(4):
        try:
            with urllib.request.urlopen(url, timeout=120) as response, temp.open("wb") as output:
                shutil.copyfileobj(response, output, 1024 * 128)
                if response.length not in (None, 0):
                    raise IOError("Truncated response")
            if path.suffix in (".zip", ".nupkg") and not zipfile.is_zipfile(temp):
                raise IOError("Invalid ZIP")
            os.replace(temp, path)
            return
        except OSError:
            if attempt == 3:
                raise
            time.sleep(2 ** attempt)


def check_binary(name, path):
    with path.open("rb") as f:
        if f.read(2) != b"MZ":
            raise ValueError(f"Invalid Windows binary {name}")


def prepare(seven):
    CACHE.mkdir(exist_ok=True, parents=True)
    DEST.mkdir(exist_ok=True, parents=True)
    engines = list(rows("bundles.txt"))
    components = list(rows("vodka-runtimes.txt"))
    sources = {CACHE / WEBVIEW: WEBVIEW_URL}
    for _, _, _, _, url in engines:
        sources[cached_engine(url)] = url
    for _, _, _, url, _ in components:
        path = CACHE / url.split("/")[-1]
        if sources.setdefault(path, url) != url:
            raise ValueError(f"Conflicting assets for {path}")
    with concurrent.futures.ThreadPoolExecutor(5) as pool:
        list(pool.map(fetch, sources.items()))

    with tempfile.TemporaryDirectory(dir=DEST) as folder:
        stage = Path(folder)
        check_binary(WEBVIEW, CACHE / WEBVIEW)
        shutil.copyfile(CACHE / WEBVIEW, stage / WEBVIEW)
        for engine, variant, tag, name, url in engines:
            original = cached_engine(url)
            with zipfile.ZipFile(original) as z:
                if engine == "larp":
                    suffix = {"NVIDIA": "", "AMD": "-amd", "Intel Arc": "-arc"}[variant]
                    build = tag.replace("-rc.", suffix + "-rc.")
                    if not z.read("Larp/BUILD.txt").startswith(f"LarpCity {build} - Windows {variant} (FULL)".encode()):
                        raise ValueError(f"Unexpected engine tag for {name}")
                else:
                    z.getinfo("vodka-launcher.exe")
                    z.getinfo("vodka.exe")
            shutil.copyfile(original, stage / name)
        opti = stage / "optiscaler"
        with zipfile.ZipFile(stage / "components.zip", "w", zipfile.ZIP_DEFLATED, compresslevel=6) as out:
            for component, _, target, url, source in components:
                original = CACHE / url.split("/")[-1]
                if original.suffix == ".7z":
                    if not opti.exists():
                        members = [s for _, _, _, u, s in components if u == url]
                        subprocess.run([seven, "x", "-y", f"-o{opti}", original, *members], check=True)
                    original = opti / source
                elif source:
                    with zipfile.ZipFile(original) as z, z.open(source) as src, (stage / "member").open("wb") as dst:
                        shutil.copyfileobj(src, dst, 128 * 1024)
                    original = stage / "member"
                if target.endswith(".dll"):
                    check_binary(target, original)
                out.write(original, component + "/" + target)
        with zipfile.ZipFile(stage / "components.zip") as z:
            if z.testzip() is not None:
                raise IOError("Damaged component pack")
        for name in [row[3] for row in engines] + ["components.zip", WEBVIEW]:
            os.replace(stage / name, DEST / name)
            print(name, (DEST / name).stat().st_size)
        # Written last so an outdated bundle set cannot silently be built with a new catalogue.
        for name in ("bundles.txt", "vodka-runtimes.txt"):
            shutil.copyfile(RESOURCES / name, DEST / name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    local_7z = ROOT / ".build-tools/7zip/7z.exe"
    parser.add_argument("--seven-zip", default=str(local_7z) if local_7z.is_file() else shutil.which("7z") or r"C:\Program Files\7-Zip\7z.exe")
    prepare(parser.parse_args().seven_zip)
