# Python · verify_emoji_native.py · Python 3/ELF · ARM双ABI、64位16KB段与JNI导出校验
import argparse
import hashlib
import json
import struct
from pathlib import Path
from zipfile import ZipFile

JNI_SYMBOL = "Java_io_github_fplus_core_hook_logic_gif_NativeEmojiPalette_native_1palette"

def elf_info(data, machine):
    assert data[:4] == b"\x7fELF" and data[5] == 1, "ELF格式或字节序错误"
    bits = data[4]
    required_alignment = 16384 if bits == 2 else 4096
    assert bits == (2 if machine == 183 else 1)
    assert struct.unpack_from("<H", data, 18)[0] == machine
    if bits == 2:
        phoff, shoff = struct.unpack_from("<QQ", data, 32)
        phsize, phcount, shsize, shcount = struct.unpack_from("<HHHH", data, 54)
    else:
        phoff, shoff = struct.unpack_from("<II", data, 28)
        phsize, phcount, shsize, shcount = struct.unpack_from("<HHHH", data, 42)
    alignments = []
    for index in range(phcount):
        offset = phoff + index * phsize
        kind = struct.unpack_from("<I", data, offset)[0]
        if kind != 1:
            continue
        if bits == 2:
            file_offset, virtual, _, size, memory, alignment = struct.unpack_from("<QQQQQQ", data, offset + 8)
        else:
            file_offset, virtual, _, size, memory, _, alignment = struct.unpack_from("<IIIIIII", data, offset + 4)
        assert alignment >= required_alignment and alignment & (alignment - 1) == 0
        assert file_offset % required_alignment == virtual % required_alignment and size <= memory and file_offset + size <= len(data)
        alignments.append(alignment)
    assert alignments

    def section(index):
        offset = shoff + index * shsize
        kind = struct.unpack_from("<I", data, offset + 4)[0]
        if bits == 2:
            start, size = struct.unpack_from("<QQ", data, offset + 24)
            link = struct.unpack_from("<I", data, offset + 40)[0]
            entry = struct.unpack_from("<Q", data, offset + 56)[0]
        else:
            start, size, link = struct.unpack_from("<III", data, offset + 16)
            entry = struct.unpack_from("<I", data, offset + 36)[0]
        assert start + size <= len(data) or kind == 8
        return kind, start, size, link, entry

    exports = set()
    for index in range(shcount):
        kind, start, size, link, entry = section(index)
        if kind != 11:
            continue
        _, strings, string_size, _, _ = section(link)
        assert entry >= (24 if bits == 2 else 16)
        for offset in range(start, start + size, entry):
            name = struct.unpack_from("<I", data, offset)[0]
            info, other, defined = struct.unpack_from("<BBH", data, offset + (4 if bits == 2 else 12))
            if info >> 4 not in (1, 2) or info & 15 != 2 or other & 3 not in (0, 3) or not defined:
                continue
            assert name < string_size
            end = data.index(0, strings + name, strings + string_size)
            exports.add(data[strings + name:end].decode("ascii"))
    return dict(bits=64 if bits == 2 else 32, machine=machine, load_alignments=alignments, required_alignment=required_alignment,
                palette_jni_exported=JNI_SYMBOL in exports)

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    assert not args.out.exists()
    rows = []
    with ZipFile(args.apk) as apk:
        abis = {name.split("/")[1] for name in apk.namelist() if name.startswith("lib/") and name.endswith(".so")}
        assert abis == {"armeabi-v7a", "arm64-v8a"}, abis
        for abi, machine in (("armeabi-v7a", 40), ("arm64-v8a", 183)):
            for library in ("libdexkit.so", "libmmkv.so", "libfreedom_emoji.so"):
                name = f"lib/{abi}/{library}"
                data = apk.read(name)
                info = elf_info(data, machine)
                if library == "libfreedom_emoji.so":
                    assert info["palette_jni_exported"], "JNI符号未导出"
                    assert min(info["load_alignments"]) >= 16384
                rows.append(dict(name=name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest(), **info))
    result = dict(apk=str(args.apk), sha256=hashlib.sha256(args.apk.read_bytes()).hexdigest(), libraries=rows, passed=True)
    args.out.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False))

if __name__ == "__main__":
    main()
