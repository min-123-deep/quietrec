#!/usr/bin/env python3
"""静录成片检查：直接解析 MP4 box，打印轨道、分辨率、时长、编码。

用法: python3 verify_mp4.py <file.mp4> [more.mp4 ...]
"""
import struct
import sys
import os


def iter_boxes(data, start, end):
    off = start
    while off + 8 <= end:
        size, typ = struct.unpack_from(">I4s", data, off)
        hdr = 8
        if size == 1:
            if off + 16 > end:
                break
            size = struct.unpack_from(">Q", data, off + 8)[0]
            hdr = 16
        elif size == 0:
            size = end - off
        if size < hdr or off + size > end:
            break
        yield typ.decode("latin1", "replace"), off + hdr, off + size
        off += size


def find(data, start, end, path):
    """按 box 路径查找，返回 (payload_start, payload_end) 或 None。"""
    cur_start, cur_end = start, end
    for name in path:
        found = None
        for typ, s, e in iter_boxes(data, cur_start, cur_end):
            if typ == name:
                found = (s, e)
                break
        if not found:
            return None
        cur_start, cur_end = found
    return cur_start, cur_end


def parse_trak(data, s, e):
    out = {}
    m = find(data, s, e, ["mdia", "hdlr"])
    if m:
        out["handler"] = data[m[0] + 8:m[0] + 12].decode("latin1", "replace")
    m = find(data, s, e, ["mdia", "mdhd"])
    if m:
        p = m[0]
        ver = data[p]
        if ver == 1:
            out["timescale"] = struct.unpack_from(">I", data, p + 20)[0]
            out["duration"] = struct.unpack_from(">Q", data, p + 24)[0]
        else:
            out["timescale"] = struct.unpack_from(">I", data, p + 12)[0]
            out["duration"] = struct.unpack_from(">I", data, p + 16)[0]
    t = find(data, s, e, ["tkhd"])
    if t:
        p = t[0]
        ver = data[p]
        off = 76 if ver == 0 else 88
        try:
            out["width"] = struct.unpack_from(">I", data, p + off)[0] / 65536.0
            out["height"] = struct.unpack_from(">I", data, p + off + 4)[0] / 65536.0
        except struct.error:
            pass
    # 视频编码四字符码
    st = find(data, s, e, ["mdia", "minf", "stbl", "stsd"])
    if st:
        p = st[0]
        try:
            if struct.unpack_from(">I", data, p + 4)[0] >= 1:
                out["codec"] = data[p + 12:p + 16].decode("latin1", "replace")
        except (struct.error, IndexError):
            pass
    return out


def load(path):
    """moov 可能在前也可能在尾部（相机/录屏常见），分两段读。"""
    size = os.path.getsize(path)
    with open(path, "rb") as f:
        head = f.read(min(4 * 1024 * 1024, size))
        if find(head, 0, len(head), ["moov"]):
            return head
        tail_len = min(32 * 1024 * 1024, size)
        f.seek(size - tail_len)
        return f.read(tail_len)


def inspect(path):
    data = load(path)
    print(f"\n📁 {os.path.basename(path)}  ({os.path.getsize(path) / 1048576:.2f} MB)")
    moov = find(data, 0, len(data), ["moov"])
    if not moov:
        # 尾部读取时 buffer 不从文件头开始，直接按 'moov' 标记定位
        idx = data.find(b"moov")
        while idx > 0:
            if idx >= 4:
                size = struct.unpack_from(">I", data, idx - 4)[0]
                if size > 8 and idx - 4 + size <= len(data):
                    moov = (idx + 4, idx - 4 + size)
                    break
            idx = data.find(b"moov", idx + 1)
    if not moov:
        print("   ✗ 找不到 moov（文件可能没写完 / 不是 MP4）")
        return False
    ok = True
    n_video = 0
    n_audio = 0
    for typ, s, e in iter_boxes(data, moov[0], moov[1]):
        if typ != "trak":
            continue
        tr = parse_trak(data, s, e)
        handler = tr.get("handler", "?")
        ts = tr.get("timescale") or 1
        dur = tr.get("duration", 0) / ts
        if handler == "vide":
            n_video += 1
            w = tr.get("width", 0)
            h = tr.get("height", 0)
            print(f"   🎬 视频轨: {w:.0f}×{h:.0f}  时长 {dur:.2f}s  编码 {tr.get('codec', '?')}")
            # 分辨率合理性
            if w < 100 or h < 100:
                print("      ⚠ 分辨率异常（可能黑屏或未写入）")
                ok = False
        elif handler == "soun":
            n_audio += 1
            print(f"   🔊 音频轨: 时长 {dur:.2f}s  (采样率 {ts})")
        else:
            print(f"   ❓ 其他轨道: {handler} {dur:.2f}s")
    if n_video == 0:
        print("   ✗ 没有视频轨")
        ok = False
    if n_audio == 0:
        print("   ⚠ 没有音频轨（录不到游戏声音，或被系统限制）")
    return ok


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    for p in sys.argv[1:]:
        try:
            inspect(p)
        except Exception as ex:
            print(f"\n📁 {p}\n   ✗ 解析失败: {ex}")
