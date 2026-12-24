#!/usr/bin/env python3
"""Verify 16 KB compatibility for an APK or .so directory:

1. Every ELF shared library for 64-bit ABIs (arm64-v8a, x86_64) has PT_LOAD segments aligned to >= 16384 bytes.
2. Inside an APK, `lib/<abi>/*.so` entries are STORED (uncompressed) and 16 KB (16384-byte) zip-aligned,
   matching Android's `zipalign -c -P 16 -v 4` page-alignment rule.
Writes a JSON report to --report if given and exits non-zero on failure.
"""

import argparse
import json
import pathlib
import struct
import sys
import zipfile

PT_LOAD = 1
REQUIRED_ALIGN = 16384  # 0x4000


def parse_elf_load_alignments(data: bytes):
    if data[:4] != b"\x7fELF":
        raise ValueError("not an ELF file")
    ei_class = data[4]
    ei_data = data[5]
    endian = "<" if ei_data == 1 else ">"
    if ei_class == 2:  # ELF64
        e_type, e_machine = struct.unpack_from(endian + "HH", data, 16)
        e_phoff = struct.unpack_from(endian + "Q", data, 32)[0]
        e_phentsize, e_phnum = struct.unpack_from(endian + "HH", data, 54)
        segments = []
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            p_type, p_flags = struct.unpack_from(endian + "II", data, off)
            p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align = struct.unpack_from(
                endian + "QQQQQQ", data, off + 8
            )
            if p_type == PT_LOAD:
                segments.append(
                    {
                        "p_offset": p_offset,
                        "p_vaddr": p_vaddr,
                        "p_filesz": p_filesz,
                        "p_align": p_align,
                        "congruent_mod_page": (p_vaddr - p_offset) % REQUIRED_ALIGN == 0,
                    }
                )
        return {"elf_class": 64, "machine": e_machine, "load_segments": segments}
    elif ei_class == 1:
        e_phoff = struct.unpack_from(endian + "I", data, 28)[0]
        e_phentsize, e_phnum = struct.unpack_from(endian + "HH", data, 42)
        segments = []
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            p_type, p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_flags, p_align = struct.unpack_from(
                endian + "IIIIIIII", data, off
            )
            if p_type == PT_LOAD:
                segments.append({"p_offset": p_offset, "p_vaddr": p_vaddr, "p_align": p_align})
        return {"elf_class": 32, "load_segments": segments}
    raise ValueError("unknown ELF class")


def find_local_header_data_offset(zip_path: str, info: zipfile.ZipInfo) -> int:
    with open(zip_path, "rb") as f:
        f.seek(info.header_offset)
        header = f.read(30)
        if len(header) < 30:
            raise ValueError("short local file header")
        sig, ver, flag, comp, mtime, mdate, crc, csize, usize, fn_len, extra_len = struct.unpack(
            "<IHHHHHIIIHH", header
        )
        if sig != 0x04034B50:
            raise ValueError("bad local header signature")
        return info.header_offset + 30 + fn_len + extra_len


def check_elf(name: str, data: bytes):
    info = parse_elf_load_alignments(data)
    segments = info["load_segments"]
    ok = len(segments) > 0 and all(
        s["p_align"] >= REQUIRED_ALIGN and s.get("congruent_mod_page", True) for s in segments
    )
    return {
        "name": name,
        "elf_class": info["elf_class"],
        "min_pt_load_align": min((s["p_align"] for s in segments), default=0),
        "max_pt_load_align": max((s["p_align"] for s in segments), default=0),
        "congruent_16k": all(s.get("congruent_mod_page", True) for s in segments),
        "ok": ok,
    }


def check_apk(apk_path: str):
    results = []
    zip_results = []
    with zipfile.ZipFile(apk_path, "r") as z:
        so_names = sorted(n for n in z.namelist() if n.startswith("lib/") and n.endswith(".so"))
        for name in so_names:
            info = z.getinfo(name)
            data = z.read(name)
            r = check_elf(name, data)
            data_off = find_local_header_data_offset(apk_path, info)
            zip_ok = (info.compress_type == zipfile.ZIP_STORED) and (data_off % REQUIRED_ALIGN == 0)
            r["compress_type"] = info.compress_type
            r["zip_data_offset"] = data_off
            r["zip_offset_mod_16384"] = data_off % REQUIRED_ALIGN
            r["zip_16k_aligned"] = zip_ok
            r["ok"] = r["ok"] and zip_ok
            results.append(r)
            zip_results.append(zip_ok)
    abis_present = sorted({n.split("/")[1] for n in so_names})
    all_ok = bool(results) and all(r["ok"] for r in results) and {"arm64-v8a", "x86_64"}.issubset(set(abis_present))
    return {
        "apk": apk_path,
        "abis_present": abis_present,
        "required_abis_present": {"arm64-v8a", "x86_64"}.issubset(set(abis_present)),
        "libraries": results,
        "ok": all_ok,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk")
    parser.add_argument("--so-dir")
    parser.add_argument("--report")
    args = parser.parse_args()

    report = {"ok": True}
    if args.apk:
        report = check_apk(args.apk)
    elif args.so_dir:
        items = []
        for so in sorted(pathlib.Path(args.so_dir).rglob("*.so")):
            items.append(check_elf(str(so), so.read_bytes()))
        report = {"so_files": items, "ok": bool(items) and all(i["ok"] for i in items)}
    else:
        parser.error("provide --apk or --so-dir")

    text = json.dumps(report, indent=2)
    print(text)
    if args.report:
        pathlib.Path(args.report).parent.mkdir(parents=True, exist_ok=True)
        pathlib.Path(args.report).write_text(text + "\n", encoding="utf-8")
    sys.exit(0 if report["ok"] else 1)


if __name__ == "__main__":
    main()
