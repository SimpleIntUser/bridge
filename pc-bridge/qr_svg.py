"""
Zero-dependency ISO/IEC 18004 QR Code SVG generator (Byte mode, ECC Level L, Versions 1..15).
Supports payloads up to ~520 bytes (plenty for bridge E2EE `pa1://pair?d=...` tokens).
"""

from __future__ import annotations

# (version, total_codewords, ec_per_block, num_blocks_g1, data_cw_g1, num_blocks_g2, data_cw_g2, align_centers)
_VERSION_SPECS: list[tuple[int, int, int, int, int, int, int, list[int]]] = [
    (1, 26, 7, 1, 19, 0, 0, []),
    (2, 44, 10, 1, 34, 0, 0, [6, 18]),
    (3, 70, 15, 1, 55, 0, 0, [6, 22]),
    (4, 100, 20, 1, 80, 0, 0, [6, 26]),
    (5, 134, 26, 1, 108, 0, 0, [6, 30]),
    (6, 172, 18, 2, 68, 0, 0, [6, 34]),
    (7, 196, 20, 2, 78, 0, 0, [6, 22, 38]),
    (8, 242, 24, 2, 97, 0, 0, [6, 24, 42]),
    (9, 292, 30, 2, 116, 0, 0, [6, 26, 46]),
    (10, 346, 18, 2, 68, 2, 69, [6, 28, 50]),
    (11, 404, 20, 4, 81, 0, 0, [6, 30, 54]),
    (12, 466, 24, 2, 92, 2, 93, [6, 32, 58]),
    (13, 532, 26, 4, 107, 0, 0, [6, 34, 62]),
    (14, 581, 30, 3, 115, 1, 116, [6, 26, 46, 66]),
    (15, 655, 22, 5, 87, 1, 88, [6, 26, 48, 70]),
]

_GF_EXP = [0] * 512
_GF_LOG = [0] * 256
_x = 1
for _i in range(255):
    _GF_EXP[_i] = _x
    _GF_LOG[_x] = _i
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
for _i in range(255, 512):
    _GF_EXP[_i] = _GF_EXP[_i - 255]


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _GF_EXP[_GF_LOG[a] + _GF_LOG[b]]


def _rs_generator_poly(degree: int) -> list[int]:
    poly = [1]
    for i in range(degree):
        root = _GF_EXP[i]
        nxt = [0] * (len(poly) + 1)
        for j, coef in enumerate(poly):
            nxt[j] ^= coef
            nxt[j + 1] ^= _gf_mul(coef, root)
        poly = nxt
    return poly


def _rs_encode(data: list[int], ec_count: int) -> list[int]:
    gen = _rs_generator_poly(ec_count)
    rem = [0] * ec_count
    for b in data:
        factor = b ^ rem[0]
        rem = rem[1:] + [0]
        for j in range(ec_count):
            rem[j] ^= _gf_mul(gen[j + 1], factor)
    return rem


def _format_bits(mask: int) -> int:
    # ECC Level L = 01
    data = (0b01 << 3) | mask
    rem = data
    for _ in range(10):
        rem = (rem << 1) ^ ((rem >> 9) * 0x537)
    bits = (data << 10) | rem
    return bits ^ 0x5412


def _version_bits(version: int) -> int:
    rem = version
    for _ in range(12):
        rem = (rem << 1) ^ ((rem >> 11) * 0x1F25)
    return (version << 12) | rem


def generate_qr_matrix(text: str) -> list[list[bool]]:
    raw = text.encode("utf-8")
    spec = None
    for s in _VERSION_SPECS:
        ver, _, _, g1_n, g1_d, g2_n, g2_d, _ = s
        total_data = g1_n * g1_d + g2_n * g2_d
        char_bits = 8 if ver <= 9 else 16
        needed_bits = 4 + char_bits + len(raw) * 8
        if (needed_bits + 7) // 8 <= total_data:
            spec = s
            break
    if spec is None:
        raise ValueError(f"QR payload too long ({len(raw)} bytes)")

    ver, _, ec_per_blk, g1_n, g1_d, g2_n, g2_d, align_centers = spec
    total_data_cw = g1_n * g1_d + g2_n * g2_d

    # Encode data bitstream (Byte mode 0100)
    bits: list[int] = [0, 1, 0, 0]
    count_bits = 8 if ver <= 9 else 16
    for shift in range(count_bits - 1, -1, -1):
        bits.append((len(raw) >> shift) & 1)
    for b in raw:
        for shift in range(7, -1, -1):
            bits.append((b >> shift) & 1)

    max_bits = total_data_cw * 8
    term_len = min(4, max_bits - len(bits))
    bits.extend([0] * term_len)
    while len(bits) % 8 != 0:
        bits.append(0)

    data_cw: list[int] = []
    for i in range(0, len(bits), 8):
        val = 0
        for j in range(8):
            val = (val << 1) | bits[i + j]
        data_cw.append(val)

    pad_bytes = [0xEC, 0x11]
    pad_idx = 0
    while len(data_cw) < total_data_cw:
        data_cw.append(pad_bytes[pad_idx & 1])
        pad_idx += 1

    # Split into blocks and compute Reed-Solomon EC
    blocks: list[list[int]] = []
    ec_blocks: list[list[int]] = []
    pos = 0
    for _ in range(g1_n):
        blk = data_cw[pos : pos + g1_d]
        pos += g1_d
        blocks.append(blk)
        ec_blocks.append(_rs_encode(blk, ec_per_blk))
    for _ in range(g2_n):
        blk = data_cw[pos : pos + g2_d]
        pos += g2_d
        blocks.append(blk)
        ec_blocks.append(_rs_encode(blk, ec_per_blk))

    # Interleave codewords
    interleaved: list[int] = []
    max_data_len = max(len(b) for b in blocks)
    for i in range(max_data_len):
        for blk in blocks:
            if i < len(blk):
                interleaved.append(blk[i])
    for i in range(ec_per_blk):
        for ec_blk in ec_blocks:
            interleaved.append(ec_blk[i])

    # Build module grid
    size = ver * 4 + 17
    grid = [[False] * size for _ in range(size)]
    is_func = [[False] * size for _ in range(size)]

    def set_func(r: int, c: int, val: bool) -> None:
        grid[r][c] = val
        is_func[r][c] = True

    # Timing patterns
    for i in range(size):
        set_func(6, i, i % 2 == 0)
        set_func(i, 6, i % 2 == 0)

    # Finder patterns + separators
    for fr, fc in [(0, 0), (0, size - 7), (size - 7, 0)]:
        for dr in range(-1, 8):
            for dc in range(-1, 8):
                rr, cc = fr + dr, fc + dc
                if 0 <= rr < size and 0 <= cc < size:
                    in_outer = 0 <= dr <= 6 and 0 <= dc <= 6
                    on_border = dr in (0, 6) or dc in (0, 6)
                    in_center = 2 <= dr <= 4 and 2 <= dc <= 4
                    set_func(rr, cc, in_outer and (on_border or in_center))

    # Alignment patterns
    for ar in align_centers:
        for ac in align_centers:
            if (ar == 6 and ac == 6) or (ar == 6 and ac == size - 7) or (ar == size - 7 and ac == 6):
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    val = max(abs(dr), abs(dc)) != 1
                    set_func(ar + dr, ac + dc, val)

    # Reserve format info & dark module
    for i in range(9):
        if i != 6:
            is_func[8][i] = True
            is_func[i][8] = True
    for i in range(8):
        is_func[8][size - 1 - i] = True
        is_func[size - 1 - i][8] = True
    set_func(size - 8, 8, True)

    # Version info (ver >= 7)
    if ver >= 7:
        vbits = _version_bits(ver)
        for i in range(18):
            bit = ((vbits >> i) & 1) == 1
            a, b = size - 11 + (i % 3), i // 3
            set_func(a, b, bit)
            set_func(b, a, bit)

    # Place data bits zig-zag
    bit_stream = [(cw >> s) & 1 for cw in interleaved for s in range(7, -1, -1)]
    bit_idx = 0
    col = size - 1
    upward = True
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for r in rows:
            for dc in (0, -1):
                c = col + dc
                if not is_func[r][c]:
                    bit = bit_stream[bit_idx] if bit_idx < len(bit_stream) else 0
                    bit_idx += 1
                    # Apply Mask 0: (r + c) % 2 == 0
                    masked = (bit == 1) ^ (((r + c) % 2) == 0)
                    grid[r][c] = masked
        col -= 2
        upward = not upward

    # Write format bits for Mask 0
    fbits = _format_bits(0)
    for i in range(6):
        grid[8][i] = ((fbits >> (14 - i)) & 1) == 1
    grid[8][7] = ((fbits >> 8) & 1) == 1
    grid[8][8] = ((fbits >> 7) & 1) == 1
    grid[7][8] = ((fbits >> 6) & 1) == 1
    for i in range(6):
        grid[5 - i][8] = ((fbits >> (5 - i)) & 1) == 1

    for i in range(8):
        grid[8][size - 1 - i] = ((fbits >> i) & 1) == 1
    for i in range(7):
        grid[size - 7 + i][8] = ((fbits >> (14 - i)) & 1) == 1

    return grid


def generate_qr_svg(text: str, quiet_zone: int = 4) -> str:
    matrix = generate_qr_matrix(text)
    size = len(matrix)
    vb = size + quiet_zone * 2
    rects = []
    for r, row in enumerate(matrix):
        for c, dark in enumerate(row):
            if dark:
                rects.append(f'<rect x="{c + quiet_zone}" y="{r + quiet_zone}" width="1" height="1"/>')
    path_rects = "".join(rects)
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {vb} {vb}" '
        f'shape-rendering="crispEdges">'
        f'<rect width="{vb}" height="{vb}" fill="#ffffff"/>'
        f'<g fill="#111827">{path_rects}</g>'
        f"</svg>"
    )
