#!/usr/bin/env python3
"""Builds a small FAT32 disk image with real files, so the reader can be tested
without mounting anything. Used for the local run; CI uses mkfs.vfat + mount."""
import struct, sys, os

BPS = 512
SPC = 8
RESERVED = 32
NUM_FATS = 2
TOTAL_SECTORS = 614400  # 300 MiB

def short_name(name, alias_index=1):
    base, _, ext = name.rpartition('.')
    if not base:
        base, ext = ext, ''
    try:
        ok = base.isascii() and ext.isascii() and len(base) <= 8 and len(ext) <= 3
    except AttributeError:
        ok = False
    if ok:
        return (base.upper()[:8].ljust(8) + ext.upper()[:3].ljust(3)).encode('ascii')
    alias = ('FILE~%d' % alias_index)
    return (alias.ljust(8) + ext.upper()[:3].ljust(3)).encode('ascii')

def lfn_entries(name, checksum):
    chars = name
    while len(chars) % 13 != 0:
        chars += '\x00'
    parts = [chars[i:i+13] for i in range(0, len(chars), 13)]
    out = []
    for idx in range(len(parts)-1, -1, -1):
        seq = idx + 1
        if idx == len(parts) - 1:
            seq |= 0x40
        e = bytearray(32)
        e[0] = seq
        p = parts[idx].ljust(13, '\uffff')
        u = p.encode('utf-16-le')
        e[1:11] = u[0:10]
        e[11] = 0x0F
        e[13] = checksum
        e[14:26] = u[10:22]
        e[28:32] = u[22:26]
        out.append(bytes(e))
    return out

def csum(short):
    s = 0
    for b in short:
        s = (((s & 1) << 7) + (s >> 1) + b) & 0xFF
    return s

class Image:
    def __init__(self, path):
        self.path = path
        self.f = open(path, 'wb')
        self.f.truncate(TOTAL_SECTORS * BPS)
        fat_sectors = 1
        while True:
            clusters = (TOTAL_SECTORS - RESERVED - NUM_FATS * fat_sectors) // SPC
            need = ((clusters + 2) * 4 + BPS - 1) // BPS
            if need <= fat_sectors:
                break
            fat_sectors = need
        self.fat_sectors = fat_sectors
        self.clusters = (TOTAL_SECTORS - RESERVED - NUM_FATS * fat_sectors) // SPC
        self.fat = bytearray(fat_sectors * BPS)
        self.set_fat(0, 0x0FFFFFF8)
        self.set_fat(1, 0x0FFFFFFF)
        self.next_free = 2
        self.write_boot()

    def write_boot(self):
        b = bytearray(512)
        b[0:3] = b'\xEB\x58\x90'
        b[3:11] = b'MSWIN4.1'
        struct.pack_into('<H', b, 11, BPS)
        b[13] = SPC
        struct.pack_into('<H', b, 14, RESERVED)
        b[16] = NUM_FATS
        struct.pack_into('<H', b, 17, 0)
        struct.pack_into('<H', b, 19, 0)
        b[21] = 0xF8
        struct.pack_into('<H', b, 22, 0)
        struct.pack_into('<H', b, 24, 63)
        struct.pack_into('<H', b, 26, 255)
        struct.pack_into('<I', b, 28, 0)
        struct.pack_into('<I', b, 32, TOTAL_SECTORS)
        struct.pack_into('<I', b, 36, self.fat_sectors)
        struct.pack_into('<H', b, 40, 0)
        struct.pack_into('<H', b, 42, 0)
        struct.pack_into('<I', b, 44, 2)
        struct.pack_into('<H', b, 48, 1)
        struct.pack_into('<H', b, 50, 6)
        b[64] = 0x80
        b[66] = 0x29
        struct.pack_into('<I', b, 67, 0x12345678)
        b[71:82] = b'SOULTEST   '
        b[82:90] = b'FAT32   '
        b[510:512] = b'\x55\xAA'
        self.f.seek(0); self.f.write(b)
        self.f.seek(6 * BPS); self.f.write(b)
        fsinfo = bytearray(512)
        struct.pack_into('<I', fsinfo, 0, 0x41615252)
        struct.pack_into('<I', fsinfo, 484, 0x61417272)
        struct.pack_into('<I', fsinfo, 488, 0xFFFFFFFF)
        struct.pack_into('<I', fsinfo, 492, 0xFFFFFFFF)
        struct.pack_into('<I', fsinfo, 508, 0xAA550000)
        self.f.seek(1 * BPS); self.f.write(fsinfo)

    def set_fat(self, cluster, value):
        struct.pack_into('<I', self.fat, cluster * 4, value)

    def alloc(self, count):
        start = self.next_free
        for i in range(count):
            nxt = start + i + 1 if i < count - 1 else 0x0FFFFFFF
            self.set_fat(start + i, nxt)
        self.next_free += count
        return start

    def cluster_offset(self, cluster):
        return (RESERVED + NUM_FATS * self.fat_sectors + (cluster - 2) * SPC) * BPS

    def write_clusters(self, cluster, data):
        self.f.seek(self.cluster_offset(cluster))
        self.f.write(data)

    def flush_fat(self):
        for i in range(NUM_FATS):
            self.f.seek((RESERVED + i * self.fat_sectors) * BPS)
            self.f.write(self.fat)

def dir_entry(name, attr, cluster, size, short=None):
    short = short or short_name(name)
    e = bytearray(32)
    e[0:11] = short
    e[11] = attr
    struct.pack_into('<H', e, 20, (cluster >> 16) & 0xFFFF)
    struct.pack_into('<H', e, 26, cluster & 0xFFFF)
    struct.pack_into('<I', e, 28, size)
    struct.pack_into('<H', e, 24, (2026 - 1980) << 9 | (12 << 5) | 19)
    struct.pack_into('<H', e, 22, (10 << 11) | (30 << 5))
    return bytes(e)

def build(path, files, dirs):
    img = Image(path)
    # cluster 2 is the root directory
    img.alloc(1)
    layout = {}
    dir_clusters = {d: img.alloc(1) for d in dirs}
    for relpath, content in files:
        need = max(1, (len(content) + BPS * SPC - 1) // (BPS * SPC))
        layout[relpath] = (img.alloc(need), content)
    # write file data
    for relpath, (cluster, content) in layout.items():
        img.write_clusters(cluster, content)
    # root directory entries
    root = bytearray()
    for d in dirs:
        if '/' in d:
            continue
        sn = short_name(d, 1)
        root += b''.join(lfn_entries(d, csum(sn)))
        root += dir_entry(d, 0x10, dir_clusters[d], 0, sn)
    for relpath in layout:
        if '/' in relpath:
            continue
        cluster, content = layout[relpath]
        sn = short_name(relpath, 2)
        root += b''.join(lfn_entries(relpath, csum(sn)))
        root += dir_entry(relpath, 0x20, cluster, len(content), sn)
    root += b'\x00'
    img.write_clusters(2, bytes(root))
    # sub directories
    for d in dirs:
        if '/' in d:
            continue
        buf = bytearray()
        buf += dir_entry('.', 0x10, dir_clusters[d], 0)
        buf += dir_entry('..', 0x10, 2, 0)
        for relpath in layout:
            if relpath.startswith(d + '/'):
                name = relpath[len(d) + 1:]
                cluster, content = layout[relpath]
                sn = short_name(name, 2)
                buf += b''.join(lfn_entries(name, csum(sn)))
                buf += dir_entry(name, 0x20, cluster, len(content), sn)
        for sub in dirs:
            if sub.startswith(d + '/') and sub.count('/') == 1:
                name = sub[len(d) + 1:]
                buf += dir_entry(name, 0x10, dir_clusters[sub], 0, short_name(name, 3))
        buf += b'\x00'
        img.write_clusters(dir_clusters[d], bytes(buf))
    img.flush_fat()
    img.f.close()

if __name__ == '__main__':
    out = sys.argv[1]
    files = [
        ('hello.txt', b'hello from Soul Read\n'),
        ('ملف عربي طويل الاسم.txt', 'محتوى عربي\n'.encode('utf-8')),
        ('big.bin', bytes(range(256)) * 2000),          # 512000 bytes, multi cluster
        ('empty.txt', b''),
        ('docs/report.txt', b'report body\n'),
        ('docs/deep/notes.md', b'# notes\n' * 100),
    ]
    dirs = ['docs', 'docs/deep']
    build(out, files, dirs)
    print('built', out)
