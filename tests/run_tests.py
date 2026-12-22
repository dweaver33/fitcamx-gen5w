#!/usr/bin/env python3
"""
FITCAMX for Gen5W — Automated Test & Binary Invariant Verification Suite
Runs:
  1. Full APK + HMG-API Mod build (optional --skip-build if already built)
  2. Host-JVM Java Unit & Mock-HTTP Integration Tests (FitcamUnitTests.java)
  3. Dalvik API 19 (KitKat) DEX bytecode & JNI symbol verification
  4. APK 4-byte zipalign, v1-only JAR signature, and 32-bit ARMv7 ELF verification
  5. AGENT_GUIDE.md strict operational invariants, Manifest, mod.json, PNG icons & shell scripts
"""
import glob
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

BASE_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
BUILD_DIR = os.path.join(BASE_DIR, "build")
TESTS_DIR = os.path.join(BASE_DIR, "tests")
sys.path.insert(0, os.path.join(BASE_DIR, "tools"))

import cloud_env

is_win = sys.platform.startswith("win")
exe_suffix = ".exe" if is_win else ""

_jdk = cloud_env.resolve_jdk()
JAVA = _jdk.java
JAVAC = _jdk.javac

SDK_DIR = cloud_env.ensure_android_sdk()
ANDROID_JAR = os.path.join(SDK_DIR, "platforms", "android-19", "android.jar")
BT_DIR = cloud_env.resolve_build_tools_dir(SDK_DIR)
DEXDUMP = os.path.join(BT_DIR, f"dexdump{exe_suffix}")
ZIPALIGN = os.path.join(BT_DIR, f"zipalign{exe_suffix}")
APKSIGNER_JAR = os.path.join(BT_DIR, "lib", "apksigner.jar")

passed = 0
failed = 0


def check(name: str, cond: bool, detail: str = ""):
    global passed, failed
    suffix = f" ({detail})" if detail else ""
    if cond:
        print(f"  [PASS] {name}{suffix}")
        passed += 1
    else:
        print(f"  [FAIL] {name}{suffix}")
        failed += 1


def run_build_if_needed(force_rebuild: bool):
    dex_path = os.path.join(BUILD_DIR, "dex", "classes.dex")
    daemon_dex_path = os.path.join(BUILD_DIR, "daemon_dex", "classes.dex")
    rearcam_jar_path = os.path.join(BUILD_DIR, "rearcam.jar")
    apk_path = os.path.join(BUILD_DIR, "Fitcamx.apk")
    classes_dir = os.path.join(BUILD_DIR, "classes")
    daemon_classes_dir = os.path.join(BUILD_DIR, "daemon_classes")
    dist_zips = glob.glob(os.path.join(BASE_DIR, "dist", "fitcamx-gen5w-v*.zip"))
    if force_rebuild or not (
        os.path.isfile(dex_path)
        and os.path.isfile(daemon_dex_path)
        and os.path.isfile(rearcam_jar_path)
        and os.path.isfile(apk_path)
        and os.path.isdir(classes_dir)
        and os.path.isdir(daemon_classes_dir)
        and len(dist_zips) >= 3
    ):
        print("=== [Step 1] Building APK & HMG-API Package ===")
        subprocess.run([sys.executable, os.path.join(BASE_DIR, "tools", "build_package.py")], check=True)
    else:
        print("=== [Step 1] Using up-to-date build artifacts in build/ and dist/ ===")


def run_java_unit_tests():
    print("\n=== [Step 2] Running Host-JVM Java Unit & Mock-HTTP Tests ===")
    with tempfile.TemporaryDirectory(prefix="fitcam_test_build_") as tmp:
        shim_out = os.path.join(tmp, "shim_classes")
        test_out = os.path.join(tmp, "test_classes")
        os.makedirs(shim_out, exist_ok=True)
        os.makedirs(test_out, exist_ok=True)

        shim_srcs = glob.glob(os.path.join(TESTS_DIR, "shims", "**", "*.java"), recursive=True)
        subprocess.run(
            [JAVAC, "--release", "8", "-cp", ANDROID_JAR, "-d", shim_out] + shim_srcs,
            check=True,
        )

        lib_jars = glob.glob(os.path.join(BASE_DIR, "app", "libs", "*.jar"))
        app_classes = os.path.join(BUILD_DIR, "classes")
        daemon_classes = os.path.join(BUILD_DIR, "daemon_classes")
        compile_cp = os.pathsep.join([shim_out, app_classes, daemon_classes, ANDROID_JAR] + lib_jars)
        subprocess.run(
            [JAVAC, "--release", "8", "-cp", compile_cp, "-d", test_out] + glob.glob(os.path.join(TESTS_DIR, "*.java")),
            check=True,
        )

        runtime_cp = os.pathsep.join([test_out, shim_out, app_classes, daemon_classes] + lib_jars + [ANDROID_JAR])
        res = subprocess.run([JAVA, "-cp", runtime_cp, "FitcamUnitTests"])
        check("FitcamUnitTests.java suite exited cleanly", res.returncode == 0)


def _audit_dex_against_api19(dex_file: str, label: str, pkg_prefix: str, api19_classes: set) -> set:
    with open(dex_file, "rb") as f:
        magic = f.read(8)
    check(f"{label} DEX header uses Dalvik KitKat magic 'dex\\n035\\0'", magic == b"dex\n035\x00", repr(magic))

    out = subprocess.check_output([DEXDUMP, "-f", dex_file], text=True)
    class_blocks = out.split("Class #")[1:]
    defined_classes = set()
    for blk in class_blocks:
        m = re.search(r"Class descriptor\s*:\s*'([^']+)'", blk)
        if m:
            defined_classes.add(m.group(1))

    super_iface_hazards = []
    for blk in class_blocks:
        m_cls = re.search(r"Class descriptor\s*:\s*'([^']+)'", blk)
        if not m_cls:
            continue
        cls = m_cls.group(1)
        m_sup = re.search(r"Superclass\s*:\s*'([^']+)'", blk)
        if m_sup:
            sup = m_sup.group(1)
            if sup not in api19_classes and sup not in defined_classes:
                super_iface_hazards.append((cls, "SUPERCLASS", sup))
        m_ifaces = re.search(r"Interfaces\s*-(.*?)Static fields\s*-", blk, re.S)
        if m_ifaces:
            for iface in re.findall(r":\s*'([^']+)'", m_ifaces.group(1)):
                if iface not in api19_classes and iface not in defined_classes:
                    super_iface_hazards.append((cls, "INTERFACE", iface))

    check(
        f"{label}: Zero missing superclass/interface Dalvik verification hazards on API 19",
        len(super_iface_hazards) == 0,
        f"{len(defined_classes)} DEX classes checked, hazards={super_iface_hazards}",
    )

    disasm = subprocess.check_output([DEXDUMP, "-d", dex_file], text=True, errors="replace")
    current_cls = None
    missing_refs = set()
    for line in disasm.splitlines():
        m_c = re.match(r"\s*Class descriptor\s*:\s*'([^']+)'", line)
        if m_c:
            current_cls = m_c.group(1)
            continue
        if current_cls and current_cls.startswith(pkg_prefix):
            if any(op in line for op in ("invoke-", "sget", "iget", "new-instance", "check-cast")):
                for ref in re.findall(r"(L[a-zA-Z0-9_/$]+;)", line):
                    if ref not in api19_classes and ref not in defined_classes:
                        missing_refs.add((current_cls, ref))

    check(f"{label}: Zero missing type references inside {pkg_prefix}*", len(missing_refs) == 0, str(sorted(missing_refs)))
    return defined_classes


def verify_dex_and_jni():
    print("\n=== [Step 3] Verifying Dalvik API 19 DEX Bytecode & JNI Keep Targets ===")
    with zipfile.ZipFile(ANDROID_JAR, "r") as z:
        api19_classes = {"L" + n[:-6] + ";" for n in z.namelist() if n.endswith(".class")}

    dex_file = os.path.join(BUILD_DIR, "dex", "classes.dex")
    defined_classes = _audit_dex_against_api19(dex_file, "Fitcamx.apk", "Lfitcamx/app/", api19_classes)

    daemon_dex_file = os.path.join(BUILD_DIR, "daemon_dex", "classes.dex")
    daemon_classes = _audit_dex_against_api19(daemon_dex_file, "svc/rearcam.jar", "Lfitcamx/rearcam/", api19_classes)
    check(
        "svc/rearcam.jar bundles RearCamDaemon, PmapParser, StandaloneRootDaemon, StandaloneInstaller, BounceRunner & BouncePolicy",
        all(
            c in daemon_classes
            for c in (
                "Lfitcamx/rearcam/RearCamDaemon;",
                "Lfitcamx/rearcam/PmapParser;",
                "Lfitcamx/rearcam/StandaloneRootDaemon;",
                "Lfitcamx/rearcam/StandaloneInstaller;",
                "Lfitcamx/rearcam/BounceRunner;",
                "Lfitcamx/rearcam/BouncePolicy;",
            )
        ),
    )

    required_jni_classes = [
        "Lfitcamx/app/Live555Bridge;",
        "Lorg/videolan/libvlc/AWindow;",
        "Lorg/videolan/libvlc/Dialog;",
        "Lorg/videolan/libvlc/LibVLC;",
        "Lorg/videolan/libvlc/Media;",
        "Lorg/videolan/libvlc/MediaDiscoverer;",
        "Lorg/videolan/libvlc/MediaDiscoverer$Description;",
        "Lorg/videolan/libvlc/MediaPlayer;",
        "Lorg/videolan/libvlc/MediaPlayer$Chapter;",
        "Lorg/videolan/libvlc/MediaPlayer$Equalizer;",
        "Lorg/videolan/libvlc/MediaPlayer$Title;",
        "Lorg/videolan/libvlc/MediaPlayer$TrackDescription;",
        "Lorg/videolan/libvlc/RendererDiscoverer;",
        "Lorg/videolan/libvlc/RendererDiscoverer$Description;",
        "Lorg/videolan/libvlc/RendererItem;",
        "Lorg/videolan/libvlc/VLCObject;",
        "Lorg/videolan/libvlc/interfaces/IMedia$Slave;",
        "Lorg/videolan/libvlc/interfaces/IMedia$Track;",
    ]
    missing_jni = [c for c in required_jni_classes if c not in defined_classes]
    check("All libvlcjni.so, libvlc.so & libfitcamx_netfix.so JNI target classes preserved in shrunk DEX", len(missing_jni) == 0, str(missing_jni))


def _audit_kitkat_elf32(so_bytes: bytes) -> tuple[bool, str]:
    """Verifies Android 4.4.2 KitKat Bionic ELF32 constraints on libfitcamx_netfix.so."""
    if len(so_bytes) < 52 or so_bytes[:4] != b"\x7fELF" or so_bytes[4] != 1 or so_bytes[5] != 1:
        return False, "not 32-bit little-endian ELF"
    e_phoff, _, _, _, e_phentsize, e_phnum, _, _, _ = struct.unpack("<IIIHHHHHH", so_bytes[28:52])
    pt_load_count = 0
    dyn_off = 0
    dyn_sz = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_offset, _, _, p_filesz, _, _, _ = struct.unpack("<IIIIIIII", so_bytes[off:off + 32])
        if p_type == 1:  # PT_LOAD
            pt_load_count += 1
        elif p_type == 2:  # PT_DYNAMIC
            dyn_off, dyn_sz = p_offset, p_filesz
    if pt_load_count > 2 or dyn_off == 0:
        return False, f"pt_load_count={pt_load_count}, dyn_off={dyn_off}"

    has_dt_hash = False
    dt_flags = 0
    for off in range(dyn_off, dyn_off + dyn_sz, 8):
        d_tag, d_val = struct.unpack("<iI", so_bytes[off:off + 8])
        if d_tag == 0:  # DT_NULL
            break
        if d_tag == 4:  # DT_HASH (mandatory on KitKat Bionic)
            has_dt_hash = True
        elif d_tag == 30:  # DT_FLAGS
            dt_flags = d_val
    if not has_dt_hash:
        return False, "missing DT_HASH (0x4) required by KitKat Bionic"
    if (dt_flags & 0x2) != 0:  # DF_SYMBOLIC rejected by KitKat Bionic
        return False, f"forbidden DF_SYMBOLIC in DT_FLAGS=0x{dt_flags:x}"
    required_syms = (
        b"libvlc.so\x00",
        b"Java_fitcamx_app_Live555Bridge_nativeSetInterfaceAddr\x00",
        b"ReceivingInterfaceAddr\x00",
        b"SendingInterfaceAddr\x00",
    )
    for sym in required_syms:
        if sym not in so_bytes:
            return False, f"missing dynamic symbol/SONAME {sym!r}"
    return True, f"PT_LOAD={pt_load_count}, DT_HASH=true, DT_FLAGS=0x{dt_flags:x}"


def verify_apk_and_elf():
    print("\n=== [Step 4] Verifying Signed APK Alignment, v1 Signature & ARMv7 Native Binaries ===")
    apk_path = os.path.join(BUILD_DIR, "Fitcamx.apk")

    align_res = subprocess.run([ZIPALIGN, "-c", "4", apk_path], capture_output=True, text=True)
    check("Fitcamx.apk passes 4-byte zipalign verification", align_res.returncode == 0)

    sig_out = subprocess.check_output([JAVA, "-jar", APKSIGNER_JAR, "verify", "--verbose", apk_path], text=True)
    v1_ok = "Verified using v1 scheme (JAR signing): true" in sig_out
    v2_off = "Verified using v2 scheme (APK Signature Scheme v2): false" in sig_out
    v3_off = "Verified using v3 scheme (APK Signature Scheme v3): false" in sig_out
    check("Fitcamx.apk uses strictly v1 JAR signing (v1=true, v2=false, v3=false)", v1_ok and v2_off and v3_off)

    expected_sos = {
        "lib/armeabi-v7a/libvlc.so",
        "lib/armeabi-v7a/libvlcjni.so",
        "lib/armeabi-v7a/libc++_shared.so",
        "lib/armeabi-v7a/libfitcamx_netfix.so",
    }
    apk_size = os.path.getsize(apk_path)
    check(
        "Fitcamx.apk size is deflated below 22 MB to preserve /data eMMC flash",
        apk_size < 22 * 1024 * 1024,
        f"{apk_size:,} bytes",
    )
    with zipfile.ZipFile(apk_path, "r") as z:
        names = set(z.namelist())
        check("APK bundles all 4 required armeabi-v7a native libraries", expected_sos.issubset(names))
        all_deflated = all(z.getinfo(so_name).compress_type == zipfile.ZIP_DEFLATED for so_name in expected_sos)
        check("All bundled .so libraries use ZIP_DEFLATED compression inside Fitcamx.apk", all_deflated)
        all_arm32 = True
        for so_name in expected_sos:
            with z.open(so_name) as sf:
                hdr = sf.read(20)
            # ELF magic \x7fELF, class=1 (32-bit), data=1 (LSB), e_machine=40 (EM_ARM)
            e_machine = struct.unpack("<H", hdr[18:20])[0]
            if hdr[:4] != b"\x7fELF" or hdr[4] != 1 or e_machine != 40:
                all_arm32 = False
        check("All bundled .so libraries are 32-bit little-endian ARM (EM_ARM=40)", all_arm32)
        netfix_ok, netfix_detail = _audit_kitkat_elf32(z.read("lib/armeabi-v7a/libfitcamx_netfix.so"))
        check("libfitcamx_netfix.so satisfies KitKat Bionic linker rules (<=2 PT_LOAD, DT_HASH, no DF_SYMBOLIC, live555 symbols)",
              netfix_ok, netfix_detail)


def read_png_dimensions(path: str):
    with open(path, "rb") as f:
        hdr = f.read(24)
    if len(hdr) < 24 or hdr[:8] != b"\x89PNG\r\n\x1a\n" or hdr[12:16] != b"IHDR":
        return None
    w, h = struct.unpack(">II", hdr[16:24])
    return (w, h)


def verify_operational_invariants():
    print("\n=== [Step 5] Verifying AGENT_GUIDE.md Invariants, Manifest, mod.json & Scripts ===")
    # 1. Privacy invariant: zero "Android Auto" mentions in app/src, app/res, or daemon/src
    aa_hits = []
    set_fixed_size_hits = []
    scan_roots = [
        os.path.join(BASE_DIR, "app", "src"),
        os.path.join(BASE_DIR, "app", "res"),
        os.path.join(BASE_DIR, "daemon", "src"),
    ]
    for scan_root in scan_roots:
        if not os.path.isdir(scan_root):
            continue
        for root, _, files in os.walk(scan_root):
            for fn in files:
                if fn.endswith((".java", ".xml")):
                    fp = os.path.join(root, fn)
                    with open(fp, "r", encoding="utf-8", errors="ignore") as f:
                        txt = f.read()
                    if re.search(r"\bandroid\s+auto\b", txt, re.I):
                        aa_hits.append(os.path.relpath(fp, BASE_DIR))
                    if fn.endswith(".java"):
                        code_no_comments = re.sub(r"/\*.*?\*/", "", txt, flags=re.S)
                        code_no_comments = re.sub(r"//[^\n]*", "", code_no_comments)
                        if ".setFixedSize(" in code_no_comments:
                            set_fixed_size_hits.append(os.path.relpath(fp, BASE_DIR))

    check("Zero 'Android Auto' references in app/src, app/res, and daemon/src", len(aa_hits) == 0, str(aa_hits))
    check("Zero SurfaceHolder.setFixedSize() calls in app/src and daemon/src", len(set_fixed_size_hits) == 0, str(set_fixed_size_hits))

    layout_main_txt = open(os.path.join(BASE_DIR, "app", "res", "layout", "activity_main.xml"), "r", encoding="utf-8").read()
    check("activity_main.xml displays 'by lemoyneiv' author credit under FITCAMX logo",
          "tv_author_credit" in layout_main_txt and 'android:text="by lemoyneiv"' in layout_main_txt)

    # 2. AndroidManifest.xml checks
    manifest_path = os.path.join(BASE_DIR, "app", "AndroidManifest.xml")
    with open(manifest_path, "r", encoding="utf-8") as f:
        manifest_txt = f.read()

    forbidden_perms = ["android.permission.REBOOT", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "WAKE_LOCK"]
    found_perms = [p for p in forbidden_perms if p in manifest_txt]
    check("AndroidManifest.xml excludes unused/system permissions (REBOOT, LOCATION, WAKE_LOCK)", len(found_perms) == 0, str(found_perms))
    check(
        "AndroidManifest.xml targets SDK 19 and preserves android.max_aspect=4.0",
        'minSdkVersion="19"' in manifest_txt and 'targetSdkVersion="19"' in manifest_txt and "android.max_aspect" in manifest_txt,
    )

    # 3. mod/mod.json checks
    mod_json_path = os.path.join(BASE_DIR, "mod", "mod.json")
    with open(mod_json_path, "r", encoding="utf-8") as f:
        mod_raw = f.read()
        mod_obj = json.loads(mod_raw)

    mod_ver = mod_obj.get("version", "")
    mod_id = mod_obj.get("id", "fitcamx-gen5w")
    check("AndroidManifest.xml versionName matches mod/mod.json version", f'android:versionName="{mod_ver}"' in manifest_txt, f"version={mod_ver}")
    valid_semver = re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-(?:alpha|beta|rc)\.(?:0|[1-9][0-9]*))?", mod_ver) is not None
    check("mod/mod.json declares authors=['lemoyneiv'] and valid semver version",
          mod_obj.get("authors") == ["lemoyneiv"] and valid_semver, f"version={mod_ver}")
    check("mod/mod.json has NO 'media.codecs' dependency", "media.codecs" not in mod_raw and "depends" not in mod_obj)
    check("mod/mod.json declares wifi.client=true and usb=['DashcamFootage']",
          mod_obj.get("wifi", {}).get("client") is True and mod_obj.get("usb") == ["DashcamFootage"])
    screenshot_svc = next((s for s in mod_obj.get("services", []) if isinstance(s, dict) and s.get("name") == "screenshot"), {})
    check("mod/mod.json declares manual root screenshot service (svc/screenshot.sh)",
          screenshot_svc.get("script") == "svc/screenshot.sh"
          and screenshot_svc.get("user") == "root"
          and screenshot_svc.get("start") == "manual"
          and screenshot_svc.get("restart") is False)
    rearcam_svc = next((s for s in mod_obj.get("services", []) if isinstance(s, dict) and s.get("name") == "rearcam"), {})
    check("mod/mod.json declares manual system rearcam jar service (svc/rearcam.jar)",
          rearcam_svc.get("jar") == "svc/rearcam.jar"
          and rearcam_svc.get("class") == "fitcamx.rearcam.RearCamDaemon"
          and rearcam_svc.get("user") == "system"
          and rearcam_svc.get("start") == "manual"
          and rearcam_svc.get("restart") is False)
    bounce_svc = next((s for s in mod_obj.get("services", []) if isinstance(s, dict) and s.get("name") == "bounce"), {})
    check("mod/mod.json declares manual root bounce jar service (svc/rearcam.jar -> BounceRunner)",
          bounce_svc.get("jar") == "svc/rearcam.jar"
          and bounce_svc.get("class") == "fitcamx.rearcam.BounceRunner"
          and bounce_svc.get("user") == "root"
          and bounce_svc.get("start") == "manual"
          and bounce_svc.get("restart") is False)

    # 4. Launcher icons 128x128
    tile_dim = read_png_dimensions(os.path.join(BASE_DIR, "mod", "icons", "tile.png"))
    dis_dim = read_png_dimensions(os.path.join(BASE_DIR, "mod", "icons", "tile_disabled.png"))
    with open(os.path.join(BASE_DIR, "mod", "icons", "tile.png"), "rb") as f1, open(os.path.join(BASE_DIR, "mod", "icons", "tile_disabled.png"), "rb") as f2:
        icons_distinct = f1.read() != f2.read()
    check("Launcher icons tile.png & tile_disabled.png are distinct 128x128 PNGs",
          tile_dim == (128, 128) and dis_dim == (128, 128) and icons_distinct,
          f"tile={tile_dim}, tile_disabled={dis_dim}")

    # 5. Shell script syntax & HMG-API mksh check-scripts.sh verification across mod/ and nemesis/
    sh_bin = shutil.which("sh")
    all_unit_scripts = (
        "mod/open.sh",
        "mod/svc/reboot.sh",
        "mod/svc/screenshot.sh",
        "nemesis/bin/service.sh",
        "nemesis/scripts/preinstall.sh",
        "nemesis/scripts/postinstall.sh",
        "nemesis/scripts/preuninstall.sh",
    )
    if sh_bin:
        for script_rel in all_unit_scripts:
            script_p = os.path.join(BASE_DIR, script_rel)
            if os.path.isfile(script_p):
                r = subprocess.run([sh_bin, "-n", script_p], capture_output=True, text=True)
                check(f"POSIX shell syntax valid: {script_rel}", r.returncode == 0, r.stderr.strip())

    hmg_dir = cloud_env.ensure_hmgapi()
    chk_script = os.path.join(hmg_dir, "tools", "check-scripts.sh")
    if os.path.isfile(chk_script) and sh_bin:
        r_chk = subprocess.run(
            [sh_bin, chk_script, os.path.join(BASE_DIR, "mod"), os.path.join(BASE_DIR, "nemesis")],
            capture_output=True,
            text=True,
        )
        check("HMG-API tools/check-scripts.sh (KitKat mksh/toolbox conformance on mod/ & nemesis/)",
              r_chk.returncode == 0, r_chk.stdout.strip())

    # 6. Release archive, Universal USB layout & Adaptive NEMESIS package conformance (04-Packages.md)
    dist_dir = os.path.join(BASE_DIR, "dist")
    expected_pkgs = [
        f"{mod_id}-v{mod_ver}-usb.zip",
        f"{mod_id}-v{mod_ver}.hmgapi.zip",
        f"{mod_id}-v{mod_ver}-nemesis-package.zip",
    ]
    missing_pkgs = [fn for fn in expected_pkgs if not os.path.isfile(os.path.join(dist_dir, fn))]
    check(f"All 3 signed v{mod_ver} release archives present in dist/", len(missing_pkgs) == 0, str(missing_pkgs))

    def fat_name_issues(zip_path: str) -> list[str]:
        issues = []
        seen = {}
        with zipfile.ZipFile(zip_path) as zf:
            for n in zf.namelist():
                parts = n.rstrip("/").split("/")
                for idx in range(1, len(parts) + 1):
                    prefix = "/".join(parts[:idx])
                    prev = seen.setdefault(prefix.lower(), prefix)
                    if prev != prefix:
                        issues.append(f"case clash: {prev} vs {prefix}")
                    seg = parts[idx - 1]
                    if any(c in seg for c in '<>:"\\|?*') or seg.endswith((".", " ")):
                        issues.append(f"invalid FAT name: {prefix}")
        return sorted(set(issues))

    for pkg_fn in expected_pkgs:
        zp = os.path.join(dist_dir, pkg_fn)
        if os.path.isfile(zp):
            errs = fat_name_issues(zp)
            check(f"FAT32/exFAT filename & case-collision check: {pkg_fn}", len(errs) == 0, str(errs))

    hmgapi_zip_path = os.path.join(dist_dir, f"{mod_id}-v{mod_ver}.hmgapi.zip")
    nem_pkg_path = os.path.join(dist_dir, f"{mod_id}-v{mod_ver}-nemesis-package.zip")
    univ_usb_path = os.path.join(dist_dir, f"{mod_id}-v{mod_ver}-usb.zip")

    if os.path.isfile(nem_pkg_path):
        with zipfile.ZipFile(nem_pkg_path) as z:
            names = set(z.namelist())
            data = z.read("NEMESIS.data").decode("utf-8")
            check("Adaptive NEMESIS package uses id=fitcamx.gen5w and version=1.1",
                  "id=fitcamx.gen5w\n" in data and "version=1.1\n" in data)
            check("Adaptive NEMESIS package has type=application and no mandatory hmgapi dependency",
                  "type=application\n" in data and 'depends=""\n' in data and "media.codecs" not in data)
            check("Adaptive NEMESIS package bundles bin/rearcam.jar, bin/service.sh, bin/open.sh, bin/lp-edit, bin/favicon.png, mod/package.zip & scripts",
                  {"bin/rearcam.jar", "bin/service.sh", "bin/open.sh", "bin/lp-edit", "bin/favicon.png",
                   "mod/id", "mod/package.zip", "scripts/preinstall.sh", "scripts/postinstall.sh",
                   "scripts/preuninstall.sh", "scripts/postuninstall.sh"}.issubset(names))
            check("Adaptive NEMESIS package declares [app.0] kind=sh (preserving /data/data/fitcamx.app on updates), [service.0] mode=background, [patch.1] & [prop.1]",
                  "[app.0]\nkind=sh\npath=bin/open.sh" in data
                  and "package=" not in data
                  and "[service.0]\nname=fitcamx-root\nkind=sh\npath=bin/service.sh\nuid=root\nmode=background" in data
                  and "[patch.1]\ntarget=/system/onebin/*/featurexml.cfg\nengine=exec\ntool=bin/lp-edit" in data
                  and "[prop.1]\nkey=persist.wifi.state\nvalue=3" in data)
            mksh_bin = shutil.which("mksh")
            if mksh_bin:
                with tempfile.TemporaryDirectory(prefix="fitcam_lp_edit_") as lp_tmp:
                    lp_script = os.path.join(lp_tmp, "lp-edit")
                    with open(lp_script, "wb") as f:
                        f.write(z.read("bin/lp-edit"))
                    os.chmod(lp_script, 0o755)
                    in_cfg = os.path.join(lp_tmp, "in.cfg")
                    out_cfg = os.path.join(lp_tmp, "out.cfg")
                    out_cfg2 = os.path.join(lp_tmp, "out2.cfg")
                    with open(in_cfg, "w", encoding="utf-8") as f:
                        f.write("-/system/etc/permissions/android.hardware.wifi.xml\n-/system/etc/permissions/com.hkmc.other.xml\n")
                    r_lp1 = subprocess.run([mksh_bin, lp_script, "featurexml", in_cfg, out_cfg], capture_output=True, text=True)
                    r_lp2 = subprocess.run([mksh_bin, lp_script, "featurexml", out_cfg, out_cfg2], capture_output=True, text=True)
                    patched_txt = open(out_cfg, encoding="utf-8").read() if os.path.isfile(out_cfg) else ""
                    check("LivePatch bin/lp-edit under mksh comments android.hardware.wifi.xml (exit 0) and passes through when already patched (exit 10)",
                          r_lp1.returncode == 0
                          and "#-/system/etc/permissions/android.hardware.wifi.xml\n" in patched_txt
                          and "\n-/system/etc/permissions/com.hkmc.other.xml\n" in patched_txt
                          and r_lp2.returncode == 10
                          and not os.path.exists(out_cfg2))
            m_short = re.search(r'short-desc="([^"]+)"', data)
            check("NEMESIS package short-desc <= 64 chars", m_short is not None and len(m_short.group(1)) <= 64,
                  f"len={len(m_short.group(1)) if m_short else 0}")
            m_detail = re.search(r'detailed-desc="([^"]+)"', data)
            check("NEMESIS package detailed-desc <= 256 chars", m_detail is not None and len(m_detail.group(1)) <= 256,
                  f"len={len(m_detail.group(1)) if m_detail else 0}")

    if os.path.isfile(univ_usb_path) and os.path.isfile(hmgapi_zip_path) and os.path.isfile(nem_pkg_path):
        with zipfile.ZipFile(univ_usb_path) as z:
            usb_names = set(z.namelist())
            usb_data = z.read("NEMESIS.data").decode("utf-8")
            hmg_member = f"HMGAPI/updates/{mod_id}-v{mod_ver}.zip"
            nem_member = "packages/fitcamx.gen5w.zip"
            check("Single universal USB zip contains BOTH HMGAPI/updates/*.zip and NEMESIS packages/fitcamx.gen5w.zip + README.txt",
                  {hmg_member, nem_member, "NEMESIS.data", "README.txt"}.issubset(usb_names))
            check("Universal USB NEMESIS.data specifies version=1.1, type=install, path=packages/fitcamx.gen5w.zip",
                  "version=1.1\n" in usb_data and "type=install\n" in usb_data and f"path={nem_member}\n" in usb_data)
            check("Universal USB embedded payloads match standalone .hmgapi.zip and -nemesis-package.zip byte-for-byte",
                  z.read(hmg_member) == open(hmgapi_zip_path, "rb").read()
                  and z.read(nem_member) == open(nem_pkg_path, "rb").read())

    vlc_mgr_src = open(os.path.join(BASE_DIR, "app", "src", "fitcamx", "app", "VlcPlayerManager.java"), "r", encoding="utf-8").read()
    check("VlcPlayerManager preserves 4-core frame-threading on 4K HEVC (no thread_type=slice option)",
          ':avcodec-options={thread_type=slice}' not in vlc_mgr_src)
    check("VlcPlayerManager isolates gallery sessions via generation counter (bindGalleryEventListener)",
          "bindGalleryEventListener(" in vlc_mgr_src and "gallerySessionActive = false" not in vlc_mgr_src)


def verify_adaptive_nemesis_lifecycle():
    print("\n=== [Step 6] End-to-End Adaptive NEMESIS Hook Simulation (Standalone, HMG-API & Migration) ===")
    sh_bin = shutil.which("sh")
    if not sh_bin:
        print("  [SKIP] POSIX sh unavailable on this host")
        return

    mod_obj = json.load(open(os.path.join(BASE_DIR, "mod", "mod.json"), encoding="utf-8"))
    mod_id = mod_obj["id"]
    mod_ver = mod_obj["version"]
    nem_pkg = os.path.join(BASE_DIR, "dist", f"{mod_id}-v{mod_ver}-nemesis-package.zip")
    univ_usb = os.path.join(BASE_DIR, "dist", f"{mod_id}-v{mod_ver}-usb.zip")
    hmg_dir = cloud_env.ensure_hmgapi()

    with tempfile.TemporaryDirectory(prefix="fitcam_e2e_nemesis_") as tmp:
        # Compile HMG-API's real host Engine so we test real HMG-API integration + UsbUpdates.scan!
        hmg_cp = os.path.join(tmp, "hmg_cp")
        os.makedirs(hmg_cp, exist_ok=True)
        hmg_java_srcs = glob.glob(os.path.join(hmg_dir, "core", "runtime", "java", "hmgapi", "engine", "*.java"))
        subprocess.run([JAVAC, "--release", "8", "-nowarn", "-Xlint:-options", "-d", hmg_cp] + hmg_java_srcs, check=True)

        daemon_cp = os.path.join(BUILD_DIR, "daemon_classes") + os.pathsep + ANDROID_JAR

        def snapshot_tree(sys_dir: str) -> dict[str, bytes]:
            snap = {}
            for root, _, files in os.walk(sys_dir):
                for fn in sorted(files):
                    fp = os.path.join(root, fn)
                    rel = os.path.relpath(fp, sys_dir).replace("\\", "/")
                    snap[rel] = open(fp, "rb").read()
            return snap

        def make_unit_root(name: str, with_hmgapi: bool):
            r = os.path.join(tmp, name)
            os.makedirs(os.path.join(r, "system", "bin"), exist_ok=True)
            os.makedirs(os.path.join(r, "system", "etc", "permissions"), exist_ok=True)
            os.makedirs(os.path.join(r, "system", "onebin", "cvev_us"), exist_ok=True)
            os.makedirs(os.path.join(r, "data", "local", "tmp", "nemesis", "stage"), exist_ok=True)
            os.makedirs(os.path.join(r, "data", "nemesis", "apps"), exist_ok=True)
            with open(os.path.join(r, "system", "build.prop"), "w", encoding="utf-8") as f:
                f.write("ro.build.product=CVEV.USA.0000.V015.012.260507\n")
            with open(os.path.join(r, "system", "onebin", "cvev_us", "featurexml.cfg"), "w", encoding="utf-8") as f:
                f.write("-/system/etc/permissions/android.hardware.wifi.xml\n-/system/etc/permissions/com.hkmc.other.xml\n")
            with open(os.path.join(r, "data", "local", "tmp", "test.props"), "w", encoding="utf-8") as f:
                f.write("ro.mobis.onebindir=cvev_us\npersist.wifi.state=1\nsys.boot_completed=1\n")
            if with_hmgapi:
                install_hmgapi_on_unit(r)
            return r

        def install_hmgapi_on_unit(r: str):
            os.makedirs(os.path.join(r, "data", "hmgapi", "mods"), exist_ok=True)
            os.makedirs(os.path.join(r, "data", "hmgapi", "settings"), exist_ok=True)
            open(os.path.join(r, "data", "hmgapi", "uninstall.sh"), "w").close()
            hmgapid_stub = os.path.join(r, "system", "bin", "hmgapid")
            with open(hmgapid_stub, "w", encoding="utf-8") as f:
                f.write(
                    "#!/bin/sh\n"
                    "case \"$1\" in\n"
                    "  ping|daemon) exit 0 ;;\n"
                    "  engine) shift; exec env "
                    f"HMGAPI_ROOT='{r}' HMGAPI_HOST=1 HMGAPI_PRODUCT=CVEV.USA.0000.V015.012.260507 HMGAPI_ONEBIN=cvev_us "
                    f"'{JAVA}' -cp '{hmg_cp}' hmgapi.engine.Engine \"$@\" ;;\n"
                    "esac\nexit 2\n"
                )
            os.chmod(hmgapid_stub, 0o755)

        def run_nemesis_cmd(unit_root: str, action: str, update: bool = False):
            apps_dir = os.path.join(unit_root, "data", "nemesis", "apps")
            pkg_id = "fitcamx.gen5w"
            pkg_dir = os.path.join(apps_dir, pkg_id)
            stage_dir = os.path.join(unit_root, "data", "local", "tmp", "nemesis", "stage", pkg_id)
            env = os.environ.copy()
            env["ROOT"] = unit_root
            env["FITCAMX_HOST_TEST"] = "1"
            env["FITCAMX_HOST_JAVA"] = JAVA
            env["FITCAMX_HOST_CLASSPATH"] = daemon_cp

            if action == "install":
                shutil.rmtree(stage_dir, ignore_errors=True)
                os.makedirs(stage_dir, exist_ok=True)
                with zipfile.ZipFile(nem_pkg, "r") as z:
                    z.extractall(stage_dir)
                if os.path.isdir(pkg_dir):
                    r_preun = subprocess.run([sh_bin, "scripts/preuninstall.sh"], cwd=pkg_dir, env=env, capture_output=True, text=True)
                    if r_preun.returncode != 0:
                        return r_preun.returncode, r_preun.stdout + r_preun.stderr
                    shutil.rmtree(pkg_dir)
                r_prein = subprocess.run([sh_bin, "scripts/preinstall.sh"], cwd=stage_dir, env=env, capture_output=True, text=True)
                if r_prein.returncode != 0:
                    shutil.rmtree(stage_dir, ignore_errors=True)
                    return r_prein.returncode, r_prein.stdout + r_prein.stderr
                shutil.copytree(stage_dir, pkg_dir)
                r_post = subprocess.run([sh_bin, "scripts/postinstall.sh"], cwd=pkg_dir, env=env, capture_output=True, text=True)
                shutil.rmtree(stage_dir, ignore_errors=True)
                return r_post.returncode, r_post.stdout + r_post.stderr
            elif action == "uninstall":
                # Invoke via a wrapper script with "uninstall" in $0 so /proc/$PPID/cmdline matches real nemesis uninstall
                uninst_driver = os.path.join(tmp, "nemesis_uninstall_runner.sh")
                with open(uninst_driver, "w", encoding="utf-8") as f:
                    f.write(f"#!/bin/sh\ncd '{pkg_dir}' && '{sh_bin}' scripts/preuninstall.sh\n")
                os.chmod(uninst_driver, 0o755)
                r_un = subprocess.run([sh_bin, uninst_driver], env=env, capture_output=True, text=True)
                if r_un.returncode == 0:
                    shutil.rmtree(pkg_dir, ignore_errors=True)
                return r_un.returncode, r_un.stdout + r_un.stderr
            raise ValueError(action)

        # Case A: Standalone NEMESIS unit (NO HMG-API installed)
        unit_a = make_unit_root("standalone_unit", with_hmgapi=False)
        stock_a = snapshot_tree(os.path.join(unit_a, "system"))
        rc_in, out_in = run_nemesis_cmd(unit_a, "install")
        mode_a = open(os.path.join(unit_a, "data", "nemesis", "apps", "fitcamx.gen5w", "mode")).read().strip()
        wifi_xml_a = os.path.isfile(os.path.join(unit_a, "system", "etc", "permissions", "android.hardware.wifi.xml"))
        cfg_a = open(os.path.join(unit_a, "system", "onebin", "cvev_us", "featurexml.cfg")).read()
        apk_a = "fitcamx.app " in open(os.path.join(unit_a, "data", "system", "packages.list")).read()
        rc_up, _ = run_nemesis_cmd(unit_a, "install", update=True)
        rc_un, out_un = run_nemesis_cmd(unit_a, "uninstall")
        after_a = snapshot_tree(os.path.join(unit_a, "system"))
        check("E2E Standalone NEMESIS (no HMG-API): installs, updates, enables Wi-Fi + APK, and restores /system byte-identically on uninstall",
              rc_in == 0 and mode_a == "standalone" and wifi_xml_a
              and "#-/system/etc/permissions/android.hardware.wifi.xml" in cfg_a
              and apk_a and rc_up == 0 and rc_un == 0 and after_a == stock_a,
              out_in.strip().splitlines()[-1] if out_in.strip() else "")

        # Case B: HMG-API unit + Universal USB stick scan + NEMESIS install/update/uninstall
        unit_b = make_unit_root("hmgapi_unit", with_hmgapi=True)
        stock_b = snapshot_tree(os.path.join(unit_b, "system"))
        stick_dir = os.path.join(tmp, "usb_stick")
        with zipfile.ZipFile(univ_usb, "r") as z:
            z.extractall(stick_dir)
        scan_env = os.environ.copy()
        scan_env.update({
            "HMGAPI_ROOT": unit_b,
            "HMGAPI_HOST": "1",
            "HMGAPI_PRODUCT": "CVEV.USA.0000.V015.012.260507",
            "HMGAPI_ONEBIN": "cvev_us",
            "HMGAPI_USB_DIRS": stick_dir,
        })
        scan_out = subprocess.check_output([JAVA, "-cp", hmg_cp, "hmgapi.engine.Engine", "usb-scan"], env=scan_env, text=True)
        scan_json = json.loads(scan_out)
        usb_pkgs = scan_json.get("packages", [])
        check("HMG-API Engine usb-scan recognizes universal -usb.zip as a valid signed fitcamx-gen5w mod update",
              len(usb_pkgs) == 1
              and usb_pkgs[0].get("id") == mod_id
              and usb_pkgs[0].get("version") == mod_ver
              and usb_pkgs[0].get("status") == "new")

        rc_hb_in, out_hb_in = run_nemesis_cmd(unit_b, "install")
        mode_b = open(os.path.join(unit_b, "data", "nemesis", "apps", "fitcamx.gen5w", "mode")).read().strip()
        in_hmg_mods = os.path.isfile(os.path.join(unit_b, "data", "hmgapi", "mods", mod_id, "mod.json"))
        no_standalone_flag = not os.path.exists(os.path.join(unit_b, "data", "nemesis", "apps", "fitcamx.gen5w", "standalone", "enabled"))
        # Exercise the installed mod's actual route with the owner's home Wi-Fi switch on.
        wifi_allow = os.path.join(unit_b, "data", "hmgapi", "settings", "allow", "home_wifi")
        os.makedirs(os.path.dirname(wifi_allow), exist_ok=True)
        open(wifi_allow, "w").close()
        subprocess.run([JAVA, "-cp", hmg_cp, "hmgapi.engine.Engine", "publish-state"], env=scan_env, check=True)
        with open(os.path.join(unit_b, "data", "hmgapi", "state", "mods-net.txt"), encoding="utf-8") as routes:
            check("Home Wi-Fi enabled: HMG-API routes FITCAMX over home Wi-Fi, not cellular",
                  f"home {mod_id}" in routes.read().splitlines())
        os.remove(wifi_allow)
        rc_hb_up, _ = run_nemesis_cmd(unit_b, "install", update=True)
        rc_hb_un, _ = run_nemesis_cmd(unit_b, "uninstall")
        after_b = snapshot_tree(os.path.join(unit_b, "system"))
        check("E2E HMG-API Mode: adaptive NEMESIS package delegates to HMG-API engine and restores /system byte-identically on uninstall",
              rc_hb_in == 0 and mode_b == "hmgapi" and in_hmg_mods and no_standalone_flag
              and rc_hb_up == 0 and rc_hb_un == 0 and after_b == stock_b,
              out_hb_in.strip().splitlines()[-1] if out_hb_in.strip() else "")

        # Case C: Standalone -> HMG-API Migration (user starts without HMG-API, later installs HMG-API & updates FITCAMX)
        unit_c = make_unit_root("migrate_unit", with_hmgapi=False)
        stock_c = snapshot_tree(os.path.join(unit_c, "system"))
        rc_c1, _ = run_nemesis_cmd(unit_c, "install")
        pref_file = os.path.join(unit_c, "data", "data", "fitcamx.app", "shared_prefs", "prefs.xml")
        os.makedirs(os.path.dirname(pref_file), exist_ok=True)
        with open(pref_file, "w", encoding="utf-8") as f:
            f.write("<map><string name='theme'>ioniq_teal</string></map>")
        # Now install HMG-API on unit_c and update fitcamx.gen5w!
        install_hmgapi_on_unit(unit_c)
        rc_c2, _ = run_nemesis_cmd(unit_c, "install", update=True)
        mode_c = open(os.path.join(unit_c, "data", "nemesis", "apps", "fitcamx.gen5w", "mode")).read().strip()
        hmg_adopted_app = os.path.isfile(os.path.join(unit_c, "data", "hmgapi", "state", "apps.json")) and (
            "fitcamx.app" in open(os.path.join(unit_c, "data", "hmgapi", "state", "apps.json")).read()
        )
        prefs_preserved = os.path.isfile(pref_file)
        no_stale_nem_backup = not os.path.exists(os.path.join(unit_c, "data", "nemesis", "backup", "fitcamx.gen5w"))
        rc_c3, _ = run_nemesis_cmd(unit_c, "uninstall")
        after_c = snapshot_tree(os.path.join(unit_c, "system"))
        after_c_without_hmgapid = {k: v for k, v in after_c.items() if k != "bin/hmgapid"}
        check("E2E Standalone -> HMG-API Migration: preserves user settings, hands off APK & Wi-Fi ownership to HMG-API, and restores /system byte-identically",
              rc_c1 == 0 and rc_c2 == 0 and mode_c == "hmgapi"
              and hmg_adopted_app and prefs_preserved and no_stale_nem_backup
              and rc_c3 == 0 and "bin/hmgapid" in after_c and after_c_without_hmgapid == stock_c)


def main():
    force_rebuild = "--rebuild" in sys.argv
    run_build_if_needed(force_rebuild)
    run_java_unit_tests()
    verify_dex_and_jni()
    verify_apk_and_elf()
    verify_operational_invariants()
    verify_adaptive_nemesis_lifecycle()

    print(f"\n============================================================")
    print(f"FINAL VERIFICATION SUMMARY: {passed} passed, {failed} failed")
    print(f"============================================================")
    sys.exit(1 if failed > 0 else 0)


if __name__ == "__main__":
    main()
