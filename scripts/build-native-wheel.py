#!/usr/bin/env python3
"""Compile pure-C Python wheels that the wheelhouse builds itself.

    build-native-wheel.py <package> [--dist DIR]
    build-native-wheel.py --all [--dist DIR]

Why this exists. Some Python packages publish no Android wheel and the Termux
User Repository builds none for the bundled interpreter, yet their extension
modules are self-contained C with no system library dependencies beyond
`libpython` and Bionic. `scripts/build-cffi-wheel.py` handles cffi; this script
compiles the remaining `built-from` entries pinned in `wheelhouse.json`
(`argon2-cffi-bindings` and `regex`) with the exact NDK revision and Termux
Python headers each entry records, runs every compiled `.so` through
`scripts/verify-android-elf.py`, and packs a deterministic wheel.

Each compiled wheel is uploaded once per package version and Python minor to
the wheelhouse prerelease, and `wheelhouse.json` then names that asset as the
entry's `url` so `scripts/build-wheelhouse.py` fetches and verifies it without
needing a compiler. docs/10-RELEASE_PLAN.md section 8.3 has the order.
"""

import argparse
import base64
import hashlib
import importlib.util
import os
import pathlib
import subprocess
import sys
import tarfile
import tempfile
import tomllib
import zipfile

REPO = pathlib.Path(__file__).resolve().parent.parent


def _load_cffi_builder():
    spec = importlib.util.spec_from_file_location("build_cffi_wheel", REPO / "scripts/build-cffi-wheel.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


RECIPES = {
    "argon2-cffi-bindings": {
        "import_pkg": "_argon2_cffi_bindings",
        "module_stem": "_ffi",
        "sources": (
            "src/_argon2_cffi_bindings/_ffi.c",
            "extras/libargon2/src/argon2.c",
            "extras/libargon2/src/blake2/blake2b.c",
            "extras/libargon2/src/core.c",
            "extras/libargon2/src/encoding.c",
            "extras/libargon2/src/ref.c",
            "extras/libargon2/src/thread.c",
        ),
        "extract_prefixes": ("src/_argon2_cffi_bindings/", "extras/libargon2/include/", "extras/libargon2/src/"),
        "include_dirs": ("extras/libargon2/include",),
        "defines": ("_CFFI_NO_LIMITED_API", "NDEBUG"),
        "extra_cflags": ("-pthread",),
        "package_root": "src/_argon2_cffi_bindings/",
        "package_exts": (".py",),
        "extra_licences": ("extras/libargon2/LICENSE",),
    },
    "regex": {
        "import_pkg": "regex",
        "module_stem": "_regex",
        "sources": (
            "src/_regex.c",
            "src/_regex_unicode.c",
        ),
        "extract_prefixes": ("src/",),
        "include_dirs": (),
        "defines": ("NDEBUG",),
        "extra_cflags": (),
        "package_root": "regex/",
        "package_exts": (".py",),
        "extra_licences": (),
    },
}


def collect_licences(project, source, extra_paths, cffi_mod):
    """Project licence files from pyproject.toml plus any vendored notices."""
    licences = dict(cffi_mod.licence_files(project, source))
    missing = [path for path in extra_paths if path not in source]
    if missing:
        sys.exit(f"FAIL the source distribution is missing vendored licence file(s): {missing}")
    for path in extra_paths:
        licences[path] = source[path]
    return licences


def pack(dest, dist_name, version, tag, import_pkg, module_path, package_files, metadata, licences, source_name):
    """Pack a compiled extension module and its Python package into a deterministic wheel.

    Stored rather than deflated, with fixed timestamps and sorted entries, so
    rebuilding from the same inputs produces identical bytes and sha256.
    """
    info = f"{dist_name}-{version}.dist-info/"
    for rel in list(package_files) + list(licences):
        if not rel or rel.startswith("/") or ".." in pathlib.PurePosixPath(rel).parts:
            sys.exit(f"FAIL unsafe path {rel!r} in wheel inputs")
    module_rel = f"{import_pkg}/{module_path.name}"
    files = {module_rel: module_path.read_bytes()}
    files.update({f"{import_pkg}/{rel}": data for rel, data in package_files.items()})
    files[f"{info}METADATA"] = metadata
    files.update({f"{info}licenses/{rel}": data for rel, data in licences.items()})
    files[f"{info}top_level.txt"] = f"{import_pkg}\n".encode()
    files[f"{info}WHEEL"] = (
        "Wheel-Version: 1.0\n"
        f"Generator: VSCodroid build-native-wheel.py (compiled from {source_name})\n"
        "Root-Is-Purelib: false\n"
        f"Tag: {tag}\n"
    ).encode()
    record = []
    for relative in sorted(files):
        digest = base64.urlsafe_b64encode(hashlib.sha256(files[relative]).digest()).rstrip(b"=").decode()
        record.append(f"{relative},sha256={digest},{len(files[relative])}")
    record.append(f"{info}RECORD,,")
    files[f"{info}RECORD"] = ("\n".join(record) + "\n").encode()
    with zipfile.ZipFile(dest, "w", zipfile.ZIP_STORED) as archive:
        for relative in sorted(files, key=lambda r: (r.startswith(info), r)):
            entry = zipfile.ZipInfo(relative, date_time=(1980, 1, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = (0o100755 if relative == module_rel else 0o100644) << 16
            archive.writestr(entry, files[relative])


def build_package(name, dist_dir):
    if name not in RECIPES:
        sys.exit(f"FAIL unknown native wheel recipe {name!r}; expected one of {', '.join(sorted(RECIPES))}")
    recipe = RECIPES[name]
    cffi_mod = _load_cffi_builder()
    wh = cffi_mod.wheelhouse()
    manifest = wh.load_manifest()
    python = manifest["python-version"]
    abi = python.replace(".", "")

    entry = next((p for p in manifest["packages"] if p["name"] == name), None)
    if entry is None or "built-from" not in entry:
        sys.exit(f"FAIL wheelhouse.json has no {name} entry with a built-from; there is nothing to build")
    version, built = entry["version"], entry["built-from"]
    if built.get("script") != "scripts/build-native-wheel.py":
        sys.exit(
            f"FAIL {name} in wheelhouse.json names built-from.script={built.get('script')!r}, "
            "expected 'scripts/build-native-wheel.py'"
        )

    ndk = cffi_mod.find_ndk(built["ndk"], os.environ, pathlib.Path.home())
    clang = cffi_mod.compiler(ndk)
    dist_name = wh.normalised(name)

    with tempfile.TemporaryDirectory(prefix=f"{dist_name}-wheel-") as tmp:
        work = pathlib.Path(tmp)
        sdist = work / built["sdist"].rsplit("/", 1)[-1]
        wh.download(built["sdist"], sdist)
        if wh.digest_of(sdist) != built["sdist-sha256"]:
            sys.exit(
                f"FAIL {sdist.name} does not match its pinned digest\n"
                f"    expected {built['sdist-sha256']}\n    got      {wh.digest_of(sdist)}"
            )

        top = f"{dist_name}-{version}/"
        with tarfile.open(sdist) as archive:
            source = cffi_mod.members(archive, top)
        missing_sources = [src for src in recipe["sources"] if src not in source]
        if missing_sources:
            sys.exit(f"FAIL {sdist.name} is missing expected source file(s): {missing_sources}")

        cffi_mod.write_tree(
            work,
            {k: v for k, v in source.items() if k.startswith(recipe["extract_prefixes"])},
        )

        usr = "data/data/com.termux/files/usr/"
        for header_pkg in built["headers"]:
            deb = work / header_pkg["url"].rsplit("/", 1)[-1]
            indexed = wh.termux_index_entry(work, deb.name)
            wh.download(header_pkg["url"], deb)
            actual = wh.digest_of(deb)
            if not (indexed.get("SHA256") == actual == header_pkg["sha256"]):
                sys.exit(
                    f"FAIL {deb.name} is not the file pinned for this build.\n"
                    f"    pinned {header_pkg['sha256']}\n    index  {indexed.get('SHA256')}\n    got    {actual}"
                )
            with wh.deb_data_tar(deb) as archive:
                cffi_mod.write_tree(
                    work / "usr",
                    {k: v for k, v in cffi_mod.members(archive, usr).items()
                     if k.startswith("include/") or (k.startswith("lib/lib") and k.endswith(".so"))},
                )

        module = work / f"{recipe['module_stem']}.cpython-{abi}-aarch64-linux-android.so"
        command = [
            str(clang), "-shared", "-fPIC", "-O2",
            *recipe["extra_cflags"],
            *[f"-D{d}" for d in recipe["defines"]],
            f"-I{work / 'usr/include' / ('python' + python)}",
            f"-I{work / 'usr/include'}",
            *[f"-I{work / inc}" for inc in recipe["include_dirs"]],
            f"-ffile-prefix-map={work}=.",
            *[str(work / src) for src in recipe["sources"]],
            f"-L{work / 'usr/lib'}", f"-lpython{python}",
            "-Wl,-z,max-page-size=16384", "-Wl,--build-id=none",
            "-o", str(module),
        ]
        print(f"{name} {version}")
        print("  compiling " + " ".join(command[1:]).replace(str(work), "<work>"))
        if subprocess.run(command).returncode != 0:
            sys.exit(f"FAIL {clang.name} could not compile {name}")

        tag = wh.required_tag(python)
        dist_dir.mkdir(parents=True, exist_ok=True)
        wheel = dist_dir / f"{dist_name}-{version}-{tag}.whl"
        project = tomllib.loads(source["pyproject.toml"].decode("utf-8"))["project"]
        pkg_root = recipe["package_root"]
        package_files = {
            k[len(pkg_root):]: v
            for k, v in source.items()
            if k.startswith(pkg_root) and k.endswith(recipe["package_exts"])
        }
        if not package_files:
            sys.exit(f"FAIL {sdist.name} has no Python package files under {pkg_root}")
        licences = collect_licences(project, source, recipe["extra_licences"], cffi_mod)

        pack(
            wheel, dist_name, version, tag, recipe["import_pkg"], module,
            package_files, source["PKG-INFO"], licences, sdist.name,
        )

        unpacked = work / "unpacked"
        with zipfile.ZipFile(wheel) as archive:
            archive.extractall(unpacked)
        expected_openssl = str(manifest["openssl-major"]) if manifest.get("openssl-major") is not None else "3"
        checked = wh.check_elves(wheel, unpacked, expected_openssl=expected_openssl, extra_lib_dirs=(work / "usr/lib",))

    print(f"\n{wheel}\n  {wheel.stat().st_size} bytes, {checked} shared object through the ELF gate")
    print(f"  sha256 {wh.digest_of(wheel)}")
    print(f"Upload it to the {manifest['release-tag']} release, then run build-wheelhouse.py --record.")
    return wheel


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("package", nargs="?", choices=sorted(RECIPES),
                        help="package name from wheelhouse.json to compile")
    parser.add_argument("--all", action="store_true",
                        help="compile all native wheel recipes")
    parser.add_argument("--dist", type=pathlib.Path, default=REPO / ".build/wheelhouse-built",
                        help="where to leave the built wheels")
    args = parser.parse_args()
    if bool(args.package) == bool(args.all):
        parser.error("pass either a package name or --all")

    targets = sorted(RECIPES) if args.all else [args.package]
    if args.all and args.dist.is_dir():
        for stale in args.dist.glob("*.whl"):
            stale.unlink()
    for target in targets:
        build_package(target, args.dist)
    return 0


if __name__ == "__main__":
    sys.exit(main())
