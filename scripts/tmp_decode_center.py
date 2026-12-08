blocks = [47, 16, 245, 238, 129, 247, 218, 102, 64, 56, 8, 234, 141, 176, 180, 150, 120, 64, 48, 13, 248, 134, 166, 140, 197, 45, 8, 100, 64, 166]
seed = 71
out = ''.join(chr((b ^ ((seed + i * 29) & 255)) & 0xFF) for i, b in enumerate(blocks))
print('center =', out)
