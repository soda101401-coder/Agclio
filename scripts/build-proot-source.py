"""Opt-in PRoot source candidate builder; no production output or CI wiring."""
import argparse
import hashlib
import json
import os
import pathlib
import re
import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
from proot_source_identity import verify_archive

REPO = pathlib.Path(__file__).resolve().parents[1]
NATIVE = REPO / "native/proot"
LOCK = NATIVE / "source-lock.json"
LEGACY_LOCK = NATIVE / "source-lock-legacy.json"
VERIFY = REPO / "native/runtime-core/verify_elf.py"
NAMES = ("libagclio_proot.so", "libagclio_proot_loader.so",
         "libagclio_proot_talloc.so", "libagclio_proot_shmem.so")


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(argv, *, cwd=None, env=None):
    subprocess.run([str(x) for x in argv], cwd=cwd, env=env, check=True)


def checked_output(argv, env):
    return subprocess.check_output([str(x) for x in argv], env=env, text=True).strip()


def selection(lock, profile, explicit):
    if profile == "selected":
        require(explicit, "selected requires --patch")
        ids = explicit
    else:
        require(not explicit, "--patch only allowed with selected")
        ids = lock["profiles"][profile]
    require(len(ids) == len(set(ids)), "Duplicate patch")
    known = {p["id"]: p for p in lock["patches"]}
    require(set(ids) <= known.keys(), "Unknown patch")
    for pid in ids:
        p = known[pid]
        require(p["base"] == lock["sources"][0]["commit"] and set(p["requires"]) <= set(ids)
                and not set(p["exclusive_with"]) & set(ids), "Incompatible patch selection")
    return sorted((known[p] for p in ids), key=lambda p: p["order"])


def safe_output(path):
    # Gradle consumes app/build/proot; never publish a source candidate there
    # or under any checkout directory. A new external directory is mandatory.
    require(path.is_absolute() and not path.exists() and not path.is_symlink(), "Output must be a new absolute directory")
    result = path.resolve()
    require(result != REPO and REPO not in result.parents and result not in REPO.parents,
            "Use a separate output outside the repository")
    require(result.parent.is_dir(), "Output parent must already exist")
    return result


def fetch(source, local, destination):
    if local:
        shutil.copyfile(local / source["archive"], destination)
    else:
        run(["curl", "--proto", "=https", "--proto-redir", "=https", "-fLsS", "--retry", "2",
             "--max-time", "300", source["url"], "-o", destination])
    verify_archive(source, destination)


def unpack(archive, destination):
    # Python 3.12 data filter rejects escaping links/special devices.
    destination.mkdir()
    with tarfile.open(archive, "r:gz") as tar:
        tar.extractall(destination, filter="data")
    roots = list(destination.iterdir())
    require(len(roots) == 1 and roots[0].is_dir() and not roots[0].is_symlink(), "Unexpected source archive")
    return roots[0]


def replace_once(text, old, new):
    require(text.count(old) == 1, "Pinned shmem source anchor changed")
    return text.replace(old, new, 1)


def adapt_shmem(source):
    # v0.7 concatenates _PATH_TMP into a fixed 256-byte buffer. The host
    # helper execl inherits PROOT_TMP_DIR from the Android launch plan.
    # Use the existing private per-environment scratch; never a package name.
    file = source / "shmem.c"
    text = file.read_text()
    text = replace_once(text, '#define ASHV_KEY_SYMLINK_PATH _PATH_TMP "ashv_key_%d"\n', "")
    text = replace_once(text, '\t\tsprintf(symlink_path, ASHV_KEY_SYMLINK_PATH, key);',
        '''		const char *tmp = getenv("PROOT_TMP_DIR");
		if (tmp == NULL || tmp[0] != '/') {
			pthread_mutex_unlock(&mutex);
			errno = EINVAL;
			return -1;
		}
		int len = snprintf(symlink_path, sizeof(symlink_path), "%s/ashv_key_%d", tmp, key);
		if (len < 0 || len >= (int)sizeof(symlink_path)) {
			pthread_mutex_unlock(&mutex);
			errno = ENAMETOOLONG;
			return -1;
		}''')
    text = replace_once(text, '\t\t\tif (symlink(num_buffer, symlink_path) == 0) break;',
        '''			if (symlink(num_buffer, symlink_path) == 0) break;
			if (errno != EEXIST) {
				int saved = errno;
				pthread_mutex_unlock(&mutex);
				errno = saved;
				return -1;
			}''')
    file.write_text(text)
    return file


def build(args):
    require(sys.version_info >= (3, 12), "Python >= 3.12 required for filtered archive extraction")
    lock_path = LOCK if args.profile in ("upstream", "enhanced", "socket-review", "hardlink-review", "enhanced-hardlink") else LEGACY_LOCK
    lock = json.loads(lock_path.read_text())
    chosen = selection(lock, "upstream" if args.profile == "legacy-upstream" else args.profile, args.patch)
    out = safe_output(args.output)
    gradle = (REPO / "app/build.gradle.kts").read_text()
    require(re.findall(r"(?m)^\s*minSdk\s*=\s*(\d+)\s*$", gradle) == [str(lock["app_min_sdk"])],
            "App minSdk changed; review source lock")
    ndk = args.ndk.resolve()
    props = (ndk / "source.properties").read_text()
    require(re.findall(r"(?m)^Pkg.Revision\s*=\s*(\S+)\s*$", props) == [lock["ndk"]], "Wrong NDK version")
    tc = ndk / "toolchains/llvm/prebuilt" / lock["host"] / "bin"
    api = lock["native_api"]
    require(api <= lock["app_min_sdk"] and (tc / f"aarch64-linux-android{api}-clang").is_file(),
            "Pinned native API is unavailable")
    cc = tc / f"aarch64-linux-android{api}-clang"
    require(os.access(cc, os.X_OK), "Missing NDK clang")
    require(args.jobs > 0, "jobs must be positive")
    # Explicit environment avoids accidental host compiler flags or mutable
    # NDK selection. Host tool versions are recorded, not claimed pinned.
    env = {"PATH": os.environ["PATH"], "LC_ALL": "C", "TZ": "UTC",
           "SOURCE_DATE_EPOCH": str(lock["source_date_epoch"]), "PYTHONHASHSEED": "0",
           "ZERO_AR_DATE": "1"}
    with tempfile.TemporaryDirectory(prefix=".agclio-proot-", dir=out.parent) as tmp:
        work = pathlib.Path(tmp)
        require(not any(c.isspace() for c in str(work) + str(ndk)), "Build paths must not contain whitespace")
        env["HOME"] = str(work / "home")
        env["TMPDIR"] = str(work / "tmp")
        pathlib.Path(env["HOME"]).mkdir()
        pathlib.Path(env["TMPDIR"]).mkdir()
        stage = work / "output"
        jni = stage / "jniLibs/arm64-v8a"
        assets = stage / "assets/proot"
        sources_dir = stage / "sources"
        for p in (jni, assets, sources_dir, work / "include/sys", work / "lib"):
            p.mkdir(parents=True)
        src = {}
        for source in lock["sources"]:
            archive = sources_dir / source["archive"]
            fetch(source, args.archives, archive)
            src[source["id"]] = unpack(archive, work / source["id"])
            for name in source["license_files"]:
                path = src[source["id"]] / name
                # Some talloc releases carry COPYING instead of LICENSE.
                if source["id"] == "talloc" and not path.is_file():
                    path = src["talloc"] / "COPYING"
                require(path.is_file(), "Missing license: " + source["id"])
                shutil.copyfile(path, assets / (source["id"] + "-" + path.name))
        # Isolate git apply from any enclosing worktree.
        if chosen:
            run(["git", "init", "--quiet"], cwd=src["proot"], env=env)
        for p in chosen:
            patch = NATIVE / "patches" / p["file"]
            require(digest(patch) == p["sha256"], "Patch checksum mismatch: " + p["id"])
            shutil.copyfile(patch, sources_dir / patch.name)
            staged_patch = sources_dir / patch.name
            require(digest(staged_patch) == p["sha256"], "Copied patch checksum mismatch")
            run(["git", "apply", "--check", staged_patch], cwd=src["proot"], env=env)
            run(["git", "apply", staged_patch], cwd=src["proot"], env=env)

        repro = [f"-ffile-prefix-map={work}=/agclio-build", f"-fdebug-prefix-map={work}=/agclio-build",
                 f"-fmacro-prefix-map={work}=/agclio-build", f"-ffile-prefix-map={ndk}=/android-ndk"]
        link = ["-Wl,-z,max-page-size=16384", "-Wl,--build-id=none", "-Wl,--no-undefined"]
        # DSH's pinned talloc 2.5.0 configure + two-object recipe,
        # but preserve a shared library and packaged SONAME.
        talloc = src["talloc"]
        answers = NATIVE / "talloc-cross-answers.txt"
        shutil.copyfile(answers, talloc / "cross-answers.txt")
        configure_env = dict(env, CC=str(cc), AR=str(tc / "llvm-ar"), RANLIB=str(tc / "llvm-ranlib"),
                             CFLAGS=shlex.join(repro + ["-O2", "-fPIC"]))
        run(["./configure", "--disable-python", "--disable-rpath", "--cross-compile",
             "--cross-answers=cross-answers.txt"], cwd=talloc, env=configure_env)
        require("UNKNOWN" not in (talloc / "cross-answers.txt").read_text(), "Unresolved talloc cross answers")
        shutil.copyfile(talloc / "cross-answers.txt", sources_dir / "talloc-configured-cross-answers.txt")
        common = ["-O2", "-fPIC", "-D_GNU_SOURCE=1", "-D_XOPEN_SOURCE_EXTENDED=1",
                  "-D__STDC_WANT_LIB_EXT1__=1", "-I" + str(talloc / "bin/default"),
                  "-I" + str(talloc), "-I" + str(talloc / "lib/replace")] + repro
        run([cc, *common, "-DSTATIC_talloc_MODULES=NULL",
             "-DSTATIC_talloc_MODULES_PROTO=extern void __talloc_dummy_module_proto(void)",
             "-c", "talloc.c", "-o", "talloc.o"], cwd=talloc, env=env)
        run([cc, *common, "-D_PUBLIC_=_PRIVATE_", "-DSTATIC_replace_builtin_MODULES=NULL",
             "-DSTATIC_replace_builtin_MODULES_PROTO=extern void __replace_builtin_dummy_module_proto(void)",
             "-c", "lib/replace/replace.c", "-o", "replace.o"], cwd=talloc, env=env)
        run([cc, "-shared", *link, "-Wl,-soname," + NAMES[2], "talloc.o", "replace.o",
             "-o", work / "lib" / NAMES[2]], cwd=talloc, env=env)
        shutil.copyfile(talloc / "talloc.h", work / "include/talloc.h")
        (work / "lib/libtalloc.so").symlink_to(NAMES[2])

        shmem = src["shmem"]
        adapted = adapt_shmem(shmem)
        shutil.copyfile(adapted, sources_dir / "shmem-agclio.c")
        # Correct v0.7 header overrides Bionic's native SysV declarations
        # with libandroid_* aliases, using the upstream exported symbols.
        shutil.copyfile(shmem / "shm.h", work / "include/sys/shm.h")
        run([cc, "-O2", "-fPIC", "-std=c11", "-D_GNU_SOURCE", "-include", "fcntl.h",
             *repro, "-shared", *link, "-Wl,-soname," + NAMES[3],
             "-Wl,--version-script=" + str(shmem / "exports.txt"), adapted,
             "-llog", "-landroid", "-o", work / "lib" / NAMES[3]], env=env)
        (work / "lib/libandroid-shmem.so").symlink_to(NAMES[3])

        proot = src["proot"] / "src"
        # Include string.h only for the affected C translation unit, not
        # the freestanding assembly loader. No untracked PRoot patch.
        extra_make = work / "android-build.mk"
        extra_make.write_text("extension/ashmem_memfd/ashmem_memfd.o: CFLAGS += -include string.h\n")
        cpp = ["-I" + str(work / "include"), "-DARG_MAX=131072",
               '-DVERSION="' + lock["sources"][0]["version"] + '"']
        make_env = dict(env, CPPFLAGS=shlex.join(cpp), CFLAGS=shlex.join(["-O2"] + repro),
                        LDFLAGS=shlex.join(["-L" + str(work / "lib")] + link),
                        LOADER_LDFLAGS=shlex.join(link))
        run(["make", "-f", "GNUmakefile", "-f", extra_make, "-j", str(args.jobs), "V=1",
             "CC=" + str(cc), "LD=" + str(cc), "GIT=false", "HAS_LOADER_32BIT=",
             "STRIP=" + str(tc / "llvm-strip"), "OBJCOPY=" + str(tc / "llvm-objcopy"),
             "OBJDUMP=" + str(tc / "llvm-objdump"), "PROOT_WITH_LIBANDROID_SHMEM=true",
             "PROOT_UNBUNDLE_LOADER=/proot-loader-is-set-by-PROOT_LOADER", "proot", "loader/loader"],
            cwd=proot, env=make_env)
        binaries = [proot / "proot", proot / "loader/loader", work / "lib" / NAMES[2], work / "lib" / NAMES[3]]
        for i, binary in enumerate(binaries):
            dest = jni / NAMES[i]
            run([tc / "llvm-strip", "-o", dest, binary], env=env)
            dest.chmod(0o755)
            role = ("proot", "loader", "shared", "shared")[i]
            command = [sys.executable, VERIFY, dest, "--role", role]
            if i >= 2:
                command += ["--soname", NAMES[i]]
            run(command, env=env)
        hashes = {f"jniLibs/arm64-v8a/{name}": digest(jni / name) for name in NAMES}
        (assets / "SHA256SUMS").write_text("".join(f"{h}  {p}\n" for p, h in sorted(hashes.items())))
        shutil.copyfile(lock_path, sources_dir / LOCK.name)
        shutil.copyfile(REPO / "scripts/proot_source_identity.py", sources_dir / "proot_source_identity.py")
        shutil.copyfile(answers, sources_dir / answers.name)
        shutil.copyfile(pathlib.Path(__file__), sources_dir / pathlib.Path(__file__).name)
        shutil.copyfile(VERIFY, sources_dir / VERIFY.name)
        shutil.copyfile(REPO / "scripts/verify-proot-bundle.py", sources_dir / "verify-proot-bundle.py")
        shutil.copyfile(extra_make, sources_dir / extra_make.name)
        record = dict(schema="agclio-proot-source-v1", origin="source", profile=args.profile,
                      acceptance="not-run", reproducibility="not-compared", abi=lock["abi"],
                      app_min_sdk=lock["app_min_sdk"], native_api=api, ndk=lock["ndk"],
                      source_date_epoch=lock["source_date_epoch"], sources=lock["sources"],
                      patches=chosen, artifact_sha256=hashes,
                      source_lock_sha256=digest(lock_path), builder_sha256=digest(pathlib.Path(__file__)),
                      verifier_sha256=digest(VERIFY), cross_answers_sha256=digest(answers),
                      configured_cross_answers_sha256=digest(talloc / "cross-answers.txt"),
                      shmem_adapted_sha256=digest(adapted),
                      build_make_fragment_sha256=digest(extra_make),
                      source_material_sha256={p.name: digest(p) for p in sorted(sources_dir.iterdir())},
                      license_sha256={p.name: digest(p) for p in sorted(assets.iterdir()) if p.name != "SHA256SUMS"},
                      compiler=checked_output([cc, "--version"], env),
                      linker=checked_output([tc / "ld.lld", "--version"], env),
                      host_tools={x: checked_output([x, "--version"], env).splitlines()[0] for x in ("make", "git", "python3")},
                      build_flags={"cpp": ["-DARG_MAX=131072", "fixed VERSION", "staged include"],
                                   "compile": ["-O2", "prefix-map", "-fPIC for libraries"],
                                   "link": link, "loader": "upstream freestanding 64-bit",
                                   "shmem": "PROOT_TMP_DIR keyed paths"})
        (assets / "provenance.json").write_text(json.dumps(record, sort_keys=True, indent=2) + "\n")
        # Verify the complete staged file set and provenance before publishing.
        run([sys.executable, REPO / "scripts/verify-proot-bundle.py", stage], env=env)
        # Never merge into an existing directory. mkdir reserves the name,
        # then rename the complete staged tree on the same filesystem.
        # On Linux os.rename replaces only an empty reserved directory.
        out.mkdir()
        try:
            stage.rename(out)
        except BaseException:
            out.rmdir()
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=pathlib.Path)
    parser.add_argument("--ndk", type=pathlib.Path, required=True)
    parser.add_argument("--archives", type=pathlib.Path, help="local directory of exact locked archives; no network fallback")
    parser.add_argument("--profile", choices=("upstream", "enhanced", "socket-review", "hardlink-review", "enhanced-hardlink", "legacy-upstream", "selected", "combined", "hardlink"), required=True)
    parser.add_argument("--patch", action="append", default=[])
    parser.add_argument("--jobs", type=int, default=1)
    build(parser.parse_args())


if __name__ == "__main__":
    main()
