from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
import argparse
import json
import os
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
SRC_JAVA = ROOT / "src" / "main" / "java"
SRC_RES = ROOT / "src" / "main" / "resources"
BUILD_DIR = ROOT / "build"
DEPS_DIR = BUILD_DIR / "deps"
CLASSES_DIR = BUILD_DIR / "classes"
DIST_DIR = ROOT / "dist"
JAR_NAME = "samosbor-music-player-1.2.1+mc26.3.jar"
INSTANCE_NAME = "26.3 Самосбор"


def extract_nested_jars(jar_path: Path, out_dir: Path) -> list[Path]:
    extracted = []
    with ZipFile(jar_path) as zf:
        for name in zf.namelist():
            if name.startswith("META-INF/jars/") and name.endswith(".jar"):
                target = out_dir / Path(name).name
                if not target.exists():
                    target.write_bytes(zf.read(name))
                extracted.append(target)
    return extracted


def collect_classpath(prism: Path) -> list[Path]:
    if DEPS_DIR.exists():
        shutil.rmtree(DEPS_DIR)
    DEPS_DIR.mkdir(parents=True, exist_ok=True)
    lib = prism / "libraries"
    mods = prism / "instances" / INSTANCE_NAME / "minecraft" / "mods"
    jars: list[Path] = []

    mc_jar = lib / "com/mojang/minecraft/26.3/minecraft-26.3-client.jar"
    if not mc_jar.is_file():
        raise FileNotFoundError(f"Missing Minecraft jar: {mc_jar}")
    jars.append(mc_jar)

    meta_file = prism / "meta/net.minecraft/26.3.json"
    metadata = json.loads(meta_file.read_bytes())
    for dep in metadata.get("libraries", []):
        parts = dep["name"].split(":")
        if len(parts) != 3:
            continue
        g, a, v = parts
        p = lib / f"{g.replace('.', '/')}/{a}/{v}/{a}-{v}.jar"
        if p.is_file():
            jars.append(p)

    loader_jar = lib / "net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar"
    if not loader_jar.is_file():
        raise FileNotFoundError(f"Missing Fabric Loader jar: {loader_jar}")
    jars.append(loader_jar)

    for pattern in ("fabric-api-*.jar", "arikeys-fabric-*.jar"):
        matches = sorted(mods.glob(pattern))
        if not matches:
            raise FileNotFoundError(f"No mod matching {pattern} in {mods}")
        for mod_jar in matches:
            jars.append(mod_jar)
            jars.extend(extract_nested_jars(mod_jar, DEPS_DIR))

    seen = set()
    unique: list[Path] = []
    for j in jars:
        key = str(j.resolve()).lower()
        if key not in seen:
            seen.add(key)
            unique.append(j)
    return unique


def build(prism: Path, install: bool) -> Path:
    javac = prism / "java/java-runtime-epsilon/bin/javac.exe"
    if not javac.is_file():
        raise FileNotFoundError(f"Missing javac: {javac}")

    if CLASSES_DIR.exists():
        shutil.rmtree(CLASSES_DIR)
    CLASSES_DIR.mkdir(parents=True, exist_ok=True)
    DIST_DIR.mkdir(parents=True, exist_ok=True)

    cp = collect_classpath(prism)
    sources = sorted(str(p) for p in SRC_JAVA.rglob("*.java"))
    if not sources:
        raise RuntimeError(f"No Java sources found in {SRC_JAVA}")

    cp_file = BUILD_DIR / "classpath.txt"
    cp_file.write_text(os.pathsep.join(str(p) for p in cp), encoding="utf-8")

    cmd = [
        str(javac),
        "--release", "25",
        "-encoding", "UTF-8",
        "-Xlint:all",
        "-d", str(CLASSES_DIR),
        "-cp", os.pathsep.join(str(p) for p in cp),
        *sources,
    ]
    print(f"Compiling {len(sources)} source files with {len(cp)} classpath entries...")
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8")
    if res.stdout:
        print(res.stdout, end="")
    if res.returncode != 0:
        raise SystemExit(res.returncode)

    for res_file in SRC_RES.rglob("*"):
        if res_file.is_file():
            rel = res_file.relative_to(SRC_RES)
            dest = CLASSES_DIR / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(res_file, dest)

    out_jar = DIST_DIR / JAR_NAME
    with ZipFile(out_jar, "w", compression=ZIP_DEFLATED) as zf:
        for file in sorted(CLASSES_DIR.rglob("*")):
            if file.is_file():
                zf.write(file, file.relative_to(CLASSES_DIR).as_posix())

    print(f"Built {out_jar} ({out_jar.stat().st_size} bytes)")

    if install:
        mods_dir = prism / "instances" / INSTANCE_NAME / "minecraft" / "mods"
        for old_jar in mods_dir.glob("samosbor-music-player-*.jar"):
            old_jar.unlink()
        target = mods_dir / JAR_NAME
        shutil.copy2(out_jar, target)
        print(f"Installed {target} ({target.stat().st_size} bytes)")

    return out_jar


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--prism", type=Path, default=Path(os.environ["APPDATA"]) / "PrismLauncher")
    parser.add_argument("--install", action="store_true")
    args = parser.parse_args()
    build(args.prism, args.install)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    main()
