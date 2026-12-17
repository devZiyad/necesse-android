#!/usr/bin/env python3
"""Fixes libinstrument.so in the Android JRE build, so a Java agent can add jars (Necesse mods do).

Its character set converter is broken: iconv_open stores through a null pointer, so
Instrumentation.appendToSystemClassLoaderSearch always segfaults. Android's platform charset is
UTF-8, so the conversion routine is replaced with a bounded copy.
"""
import hashlib
import sys

ORIGINAL = '1511b725cfb8b75db8f1a7843a846df9da92bc3b2c06301a4f9ab9f7dc0f3ea9'
OFFSET = 0x4288  # convertUtf8ToPlatformString(from, length, to, capacity)
# Assembled from:
#       cmp w1, w3; b.ge 2f; mov x8, #0
#   0:  cmp w8, w1; b.ge 1f; ldrb w9, [x0, x8]; strb w9, [x2, x8]; add x8, x8, #1; b 0b
#   1:  strb wzr, [x2, x8]; mov w0, w1; ret
#   2:  mov w0, #-1; ret
COPY = bytes.fromhex('3f00036b6a010054080080d21f01016baa0000540968683849682838'
                     '08050091fbffff175f682838e003012ac0035fd600008012c0035fd6')

path = sys.argv[1]
with open(path, 'rb') as f:
    data = bytearray(f.read())
found = hashlib.sha256(data).hexdigest()
if found != ORIGINAL:
    sys.exit(f'{path}: not the libinstrument.so this patch was written for ({found})')
data[OFFSET:OFFSET + len(COPY)] = COPY
with open(path, 'wb') as f:
    f.write(data)
