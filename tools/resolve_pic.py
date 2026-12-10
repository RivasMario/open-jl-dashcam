#!/usr/bin/env python3
"""Resolve Ghidra 'DAT_xxxx + 0xYYYY' PIC expressions in decompiled C to global vaddrs.

Ghidra loaded the .so at image base 0x10000. A literal-pool word at DAT_xxxx plus the
folded PC constant gives an address; for '**(T **)(...)' forms that address is a GOT slot
whose in-place R_ARM_RELATIVE addend is the real global.
Usage: resolve_pic.py <lib.so> <decomp.c> [function-name-filter]
"""
import re, struct, subprocess, sys

BASE = 0x10000
so = open(sys.argv[1], 'rb').read()
# LOAD segments: (vaddr, offset, filesz)
SEGS = [(0x0, 0x0, 0xa8762), (0xaa2a4, 0xa92a4, 0x2f84)]

def rd32(vaddr):
    for va, off, sz in SEGS:
        if va <= vaddr < va + sz:
            return struct.unpack_from('<I', so, off + vaddr - va)[0]
    return None

GOTSYM = {}
for l in subprocess.run(['readelf', '-rW', sys.argv[1]], capture_output=True, text=True).stdout.splitlines():
    f = l.split()
    if len(f) >= 5 and 'GLOB_DAT' in f[2]:
        GOTSYM[int(f[0], 16)] = f[4]
src = open(sys.argv[2]).read()
flt = sys.argv[3] if len(sys.argv) > 3 else None
cur = None
for line in src.splitlines():
    m = re.match(r'/\* ==== (\S+) @', line)
    if m:
        cur = m.group(1)
        continue
    if flt and cur and flt not in cur:
        continue
    for star, dat, add in re.findall(r'(\*\*?)\s*\([^()]*\)\s*\(DAT_([0-9a-f]+) \+ 0x([0-9a-f]+)\)', line):
        lit = rd32(int(dat, 16) - BASE)
        if lit is None:
            continue
        addr = (lit + int(add, 16)) & 0xffffffff
        va = addr - BASE
        if star == '**':
            tgt = rd32(va)
            res = f'GOT@{va:#x} -> ' + (GOTSYM.get(va) or (f'{tgt:#x}' if tgt else '?'))
        else:
            res = f'direct global {va:#x}'
        print(f'{cur}: DAT_{dat}+0x{add} [{star}] {res}   | {line.strip()[:110]}')
