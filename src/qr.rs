// Pure Rust QR Code Model 2 SVG generator (Byte mode, ECC Level M, Versions 1..10).
// Supports up to ~213 UTF-8 bytes cleanly (plenty for any LAN/.local URL).

const GF_EXP: [u8; 512] = {
    let mut table = [0u8; 512];
    let mut x: u16 = 1;
    let mut i = 0;
    while i < 255 {
        table[i] = x as u8;
        table[i + 255] = x as u8;
        x <<= 1;
        if x >= 256 {
            x ^= 0x11d;
        }
        i += 1;
    }
    table[510] = table[0];
    table[511] = table[1];
    table
};

const GF_LOG: [u8; 256] = {
    let mut table = [0u8; 256];
    let mut i = 0;
    while i < 255 {
        table[GF_EXP[i] as usize] = i as u8;
        i += 1;
    }
    table
};

fn gf_mul(a: u8, b: u8) -> u8 {
    if a == 0 || b == 0 {
        0
    } else {
        GF_EXP[GF_LOG[a as usize] as usize + GF_LOG[b as usize] as usize]
    }
}

fn rs_generator_poly(degree: usize) -> Vec<u8> {
    let mut poly = vec![1u8];
    for i in 0..degree {
        let root = GF_EXP[i];
        let mut next = vec![0u8; poly.len() + 1];
        for (j, &c) in poly.iter().enumerate() {
            next[j] ^= c;
            next[j + 1] ^= gf_mul(c, root);
        }
        poly = next;
    }
    poly
}

fn rs_encode(data: &[u8], ec_len: usize) -> Vec<u8> {
    let gen = rs_generator_poly(ec_len);
    let mut rem = vec![0u8; data.len() + ec_len];
    rem[..data.len()].copy_from_slice(data);
    for i in 0..data.len() {
        let factor = rem[i];
        if factor != 0 {
            for j in 0..gen.len() {
                rem[i + j] ^= gf_mul(gen[j], factor);
            }
        }
    }
    rem[data.len()..].to_vec()
}

// Version specs for ECC Level M (versions 1..10):
// (version, total_data_codewords, ec_per_block, g1_blocks, g1_data, g2_blocks, g2_data)
struct VersionSpec {
    version: usize,
    total_data: usize,
    ec_per_block: usize,
    g1_blocks: usize,
    g1_data: usize,
    g2_blocks: usize,
    g2_data: usize,
}

const SPECS_M: [VersionSpec; 10] = [
    VersionSpec { version: 1, total_data: 16, ec_per_block: 10, g1_blocks: 1, g1_data: 16, g2_blocks: 0, g2_data: 0 },
    VersionSpec { version: 2, total_data: 28, ec_per_block: 16, g1_blocks: 1, g1_data: 28, g2_blocks: 0, g2_data: 0 },
    VersionSpec { version: 3, total_data: 44, ec_per_block: 26, g1_blocks: 1, g1_data: 44, g2_blocks: 0, g2_data: 0 },
    VersionSpec { version: 4, total_data: 64, ec_per_block: 18, g1_blocks: 2, g1_data: 32, g2_blocks: 0, g2_data: 0 },
    VersionSpec { version: 5, total_data: 86, ec_per_block: 24, g1_blocks: 2, g1_data: 43, g2_blocks: 0, g2_data: 0 },
    VersionSpec { version: 6, total_data: 108, ec_per_block: 16, g1_blocks: 4, g1_data: 27, g2_blocks: 0, g2_data: 0 },
    VersionSpec { version: 7, total_data: 124, ec_per_block: 18, g1_blocks: 4, g1_data: 31, g2_blocks: 0, g2_data: 0 },
    VersionSpec { version: 8, total_data: 154, ec_per_block: 22, g1_blocks: 2, g1_data: 38, g2_blocks: 2, g2_data: 39 },
    VersionSpec { version: 9, total_data: 182, ec_per_block: 22, g1_blocks: 3, g1_data: 36, g2_blocks: 2, g2_data: 37 },
    VersionSpec { version: 10, total_data: 216, ec_per_block: 26, g1_blocks: 4, g1_data: 43, g2_blocks: 1, g2_data: 44 },
];

fn alignment_centers(version: usize) -> &'static [usize] {
    match version {
        1 => &[],
        2 => &[6, 18],
        3 => &[6, 22],
        4 => &[6, 26],
        5 => &[6, 30],
        6 => &[6, 34],
        7 => &[6, 22, 38],
        8 => &[6, 24, 42],
        9 => &[6, 26, 46],
        10 => &[6, 28, 50],
        _ => &[],
    }
}

fn push_bits(bits: &mut Vec<u8>, val: u32, count: usize) {
    for i in (0..count).rev() {
        bits.push(((val >> i) & 1) as u8);
    }
}

fn alnum_val(b: u8) -> Option<u32> {
    match b {
        b'0'..=b'9' => Some((b - b'0') as u32),
        b'A'..=b'Z' => Some((b - b'A') as u32 + 10),
        b' ' => Some(36),
        b'$' => Some(37),
        b'%' => Some(38),
        b'*' => Some(39),
        b'+' => Some(40),
        b'-' => Some(41),
        b'.' => Some(42),
        b'/' => Some(43),
        b':' => Some(44),
        _ => None,
    }
}

fn encode_data(bytes: &[u8]) -> Option<(&'static VersionSpec, Vec<u8>)> {
    // Check if we can split lowercase scheme ("http"/"https") in Byte mode + rest in Alphanumeric mode
    let split_idx = if bytes.starts_with(b"http://") && bytes[4..].iter().all(|&b| alnum_val(b).is_some()) {
        Some(4usize)
    } else if bytes.starts_with(b"https://") && bytes[5..].iter().all(|&b| alnum_val(b).is_some()) {
        Some(5usize)
    } else {
        None
    };

    let spec = SPECS_M.iter().find(|s| {
        let bit_len = if let Some(sp) = split_idx {
            let byte_cc = if s.version <= 9 { 8 } else { 16 };
            let alnum_cc = if s.version <= 9 { 9 } else if s.version <= 26 { 11 } else { 13 };
            let rest_len = bytes.len() - sp;
            let alnum_bits = (rest_len / 2) * 11 + (rest_len % 2) * 6;
            (4 + byte_cc + sp * 8) + (4 + alnum_cc + alnum_bits)
        } else {
            let len_bits = if s.version <= 9 { 8 } else { 16 };
            4 + len_bits + bytes.len() * 8
        };
        bit_len <= s.total_data * 8
    })?;

    let mut bits = Vec::with_capacity(spec.total_data * 8);
    if let Some(sp) = split_idx {
        let byte_cc = if spec.version <= 9 { 8 } else { 16 };
        let alnum_cc = if spec.version <= 9 { 9 } else { 11 };
        push_bits(&mut bits, 0b0100, 4);
        push_bits(&mut bits, sp as u32, byte_cc);
        for &b in &bytes[..sp] {
            push_bits(&mut bits, b as u32, 8);
        }
        let rest = &bytes[sp..];
        push_bits(&mut bits, 0b0010, 4);
        push_bits(&mut bits, rest.len() as u32, alnum_cc);
        let mut i = 0;
        while i + 1 < rest.len() {
            let v = alnum_val(rest[i]).unwrap() * 45 + alnum_val(rest[i + 1]).unwrap();
            push_bits(&mut bits, v, 11);
            i += 2;
        }
        if i < rest.len() {
            push_bits(&mut bits, alnum_val(rest[i]).unwrap(), 6);
        }
    } else {
        let len_bits = if spec.version <= 9 { 8 } else { 16 };
        push_bits(&mut bits, 0b0100, 4); // Byte mode
        push_bits(&mut bits, bytes.len() as u32, len_bits);
        for &b in bytes {
            push_bits(&mut bits, b as u32, 8);
        }
    }

    let max_bits = spec.total_data * 8;
    let term = (max_bits - bits.len()).min(4);
    for _ in 0..term {
        bits.push(0);
    }
    while bits.len() % 8 != 0 {
        bits.push(0);
    }

    let mut codewords = Vec::with_capacity(spec.total_data);
    for chunk in bits.chunks(8) {
        let mut byte = 0u8;
        for &b in chunk {
            byte = (byte << 1) | b;
        }
        codewords.push(byte);
    }

    let pad = [0xec, 0x11];
    let mut pad_idx = 0;
    while codewords.len() < spec.total_data {
        codewords.push(pad[pad_idx % 2]);
        pad_idx += 1;
    }

    // Split into blocks & compute Reed-Solomon EC
    let mut data_blocks = Vec::new();
    let mut ec_blocks = Vec::new();
    let mut pos = 0;
    for _ in 0..spec.g1_blocks {
        let blk = codewords[pos..pos + spec.g1_data].to_vec();
        ec_blocks.push(rs_encode(&blk, spec.ec_per_block));
        data_blocks.push(blk);
        pos += spec.g1_data;
    }
    for _ in 0..spec.g2_blocks {
        let blk = codewords[pos..pos + spec.g2_data].to_vec();
        ec_blocks.push(rs_encode(&blk, spec.ec_per_block));
        data_blocks.push(blk);
        pos += spec.g2_data;
    }

    let max_data_len = spec.g1_data.max(spec.g2_data);
    let mut final_bytes = Vec::new();
    for i in 0..max_data_len {
        for blk in &data_blocks {
            if i < blk.len() {
                final_bytes.push(blk[i]);
            }
        }
    }
    for i in 0..spec.ec_per_block {
        for ec in &ec_blocks {
            final_bytes.push(ec[i]);
        }
    }

    Some((spec, final_bytes))
}

fn place_finder(grid: &mut [Vec<i8>], reserved: &mut [Vec<bool>], r0: isize, c0: isize) {
    let n = grid.len() as isize;
    for dr in -1..=7 {
        for dc in -1..=7 {
            let r = r0 + dr;
            let c = c0 + dc;
            if r < 0 || r >= n || c < 0 || c >= n {
                continue;
            }
            let dark = if dr == -1 || dr == 7 || dc == -1 || dc == 7 {
                0
            } else if dr == 0 || dr == 6 || dc == 0 || dc == 6 {
                1
            } else if (2..=4).contains(&dr) && (2..=4).contains(&dc) {
                1
            } else {
                0
            };
            grid[r as usize][c as usize] = dark;
            reserved[r as usize][c as usize] = true;
        }
    }
}

fn place_alignment(grid: &mut [Vec<i8>], reserved: &mut [Vec<bool>], cr: usize, cc: usize) {
    if reserved[cr][cc] {
        return;
    }
    for dr in -2isize..=2 {
        for dc in -2isize..=2 {
            let r = (cr as isize + dr) as usize;
            let c = (cc as isize + dc) as usize;
            let dark = if dr.abs() == 2 || dc.abs() == 2 || (dr == 0 && dc == 0) { 1 } else { 0 };
            grid[r][c] = dark;
            reserved[r][c] = true;
        }
    }
}

fn format_bits_m(mask: usize) -> u16 {
    // ECC Level M = 00
    let data: u16 = ((0b00 << 3) | (mask as u16)) & 0x1f;
    let mut rem = data << 10;
    let poly: u16 = 0b10100110111;
    for i in (10..=14).rev() {
        if (rem & (1 << i)) != 0 {
            rem ^= poly << (i - 10);
        }
    }
    ((data << 10) | rem) ^ 0b101010000010010
}

fn version_bits(version: usize) -> u32 {
    let mut rem = (version as u32) << 12;
    let poly: u32 = 0b1111100100101;
    for i in (12..=17).rev() {
        if (rem & (1 << i)) != 0 {
            rem ^= poly << (i - 12);
        }
    }
    ((version as u32) << 12) | rem
}

fn apply_format_and_version(grid: &mut [Vec<i8>], version: usize, mask: usize) {
    let n = grid.len();
    let fmt = format_bits_m(mask);
    for i in 0..15 {
        let bit = ((fmt >> i) & 1) as i8;
        // Vertical (col 8)
        if i < 6 {
            grid[i][8] = bit;
        } else if i < 8 {
            grid[i + 1][8] = bit;
        } else {
            grid[n - 15 + i][8] = bit;
        }
        // Horizontal (row 8)
        if i < 8 {
            grid[8][n - 1 - i] = bit;
        } else if i == 8 {
            grid[8][7] = bit;
        } else {
            grid[8][14 - i] = bit;
        }
    }

    if version >= 7 {
        let vbits = version_bits(version);
        for i in 0..18 {
            let bit = ((vbits >> i) & 1) as i8;
            let r = i / 3;
            let c = n - 11 + (i % 3);
            grid[r][c] = bit;
            grid[c][r] = bit;
        }
    }
}

fn mask_fn(mask: usize, r: usize, c: usize) -> bool {
    match mask {
        0 => (r + c) % 2 == 0,
        1 => r % 2 == 0,
        2 => c % 3 == 0,
        3 => (r + c) % 3 == 0,
        4 => ((r / 2) + (c / 3)) % 2 == 0,
        5 => ((r * c) % 2) + ((r * c) % 3) == 0,
        6 => (((r * c) % 2) + ((r * c) % 3)) % 2 == 0,
        7 => (((r + c) % 2) + ((r * c) % 3)) % 2 == 0,
        _ => false,
    }
}

fn penalty_score(grid: &[Vec<i8>]) -> usize {
    let n = grid.len();
    let mut score = 0usize;
    // Rule 1: 5+ consecutive same color in rows/cols
    for r in 0..n {
        let mut run = 1;
        for c in 1..n {
            if grid[r][c] == grid[r][c - 1] {
                run += 1;
            } else {
                if run >= 5 {
                    score += 3 + (run - 5);
                }
                run = 1;
            }
        }
        if run >= 5 {
            score += 3 + (run - 5);
        }
    }
    for c in 0..n {
        let mut run = 1;
        for r in 1..n {
            if grid[r][c] == grid[r - 1][c] {
                run += 1;
            } else {
                if run >= 5 {
                    score += 3 + (run - 5);
                }
                run = 1;
            }
        }
        if run >= 5 {
            score += 3 + (run - 5);
        }
    }
    // Rule 2: 2x2 blocks
    for r in 0..n - 1 {
        for c in 0..n - 1 {
            let v = grid[r][c];
            if grid[r][c + 1] == v && grid[r + 1][c] == v && grid[r + 1][c + 1] == v {
                score += 3;
            }
        }
    }
    // Rule 3: finder-like pattern 1011101 with 4 light modules before or after
    let p1 = [1i8, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0];
    let p2 = [0i8, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1];
    for r in 0..n {
        for c in 0..=n.saturating_sub(11) {
            if grid[r][c..c + 11] == p1 || grid[r][c..c + 11] == p2 {
                score += 40;
            }
        }
    }
    for c in 0..n {
        for r in 0..=n.saturating_sub(11) {
            let mut m1 = true;
            let mut m2 = true;
            for k in 0..11 {
                if grid[r + k][c] != p1[k] {
                    m1 = false;
                }
                if grid[r + k][c] != p2[k] {
                    m2 = false;
                }
            }
            if m1 || m2 {
                score += 40;
            }
        }
    }
    // Rule 4: dark ratio
    let dark: usize = grid.iter().flatten().filter(|&&v| v == 1).count();
    let pct = (dark * 100) / (n * n);
    let diff = pct.abs_diff(50) / 5;
    score + diff * 10
}

pub fn encode_matrix(text: &str) -> Option<Vec<Vec<i8>>> {
    let (spec, codewords) = encode_data(text.as_bytes())?;
    let n = spec.version * 4 + 17;
    let mut base = vec![vec![0i8; n]; n];
    let mut reserved = vec![vec![false; n]; n];

    place_finder(&mut base, &mut reserved, 0, 0);
    place_finder(&mut base, &mut reserved, 0, n as isize - 7);
    place_finder(&mut base, &mut reserved, n as isize - 7, 0);

    for i in 8..n - 8 {
        let bit = if i % 2 == 0 { 1 } else { 0 };
        base[6][i] = bit;
        reserved[6][i] = true;
        base[i][6] = bit;
        reserved[i][6] = true;
    }

    let centers = alignment_centers(spec.version);
    for &r in centers {
        for &c in centers {
            place_alignment(&mut base, &mut reserved, r, c);
        }
    }

    // Reserve format areas + dark module
    for i in 0..9 {
        reserved[8][i] = true;
        reserved[i][8] = true;
    }
    for i in n - 8..n {
        reserved[8][i] = true;
        reserved[i][8] = true;
    }
    base[4 * spec.version + 9][8] = 1;
    reserved[4 * spec.version + 9][8] = true;

    if spec.version >= 7 {
        for r in 0..6 {
            for c in n - 11..n - 8 {
                reserved[r][c] = true;
                reserved[c][r] = true;
            }
        }
    }

    // Place data bits in zigzag
    let total_bits = codewords.len() * 8;
    let mut bit_idx = 0usize;
    let mut col = (n as isize) - 1;
    let mut upward = true;
    while col > 0 {
        if col == 6 {
            col -= 1;
        }
        for step in 0..n {
            let r = if upward { n - 1 - step } else { step };
            for dc in 0..2 {
                let c = (col - dc) as usize;
                if !reserved[r][c] {
                    let bit = if bit_idx < total_bits {
                        ((codewords[bit_idx / 8] >> (7 - (bit_idx % 8))) & 1) as i8
                    } else {
                        0
                    };
                    base[r][c] = bit;
                    bit_idx += 1;
                }
            }
        }
        upward = !upward;
        col -= 2;
    }

    let mut best_grid = None;
    let mut best_score = usize::MAX;

    for mask in 0..8 {
        let mut g = base.clone();
        for r in 0..n {
            for c in 0..n {
                if !reserved[r][c] && mask_fn(mask, r, c) {
                    g[r][c] ^= 1;
                }
            }
        }
        apply_format_and_version(&mut g, spec.version, mask);
        let sc = penalty_score(&g);
        if sc < best_score {
            best_score = sc;
            best_grid = Some(g);
        }
    }

    best_grid
}

pub fn render_svg(text: &str) -> Option<String> {
    let g = encode_matrix(text)?;
    let n = g.len();
    let quiet = 5;
    let total = n + quiet * 2;
    let mut rects = String::with_capacity(n * n * 16);
    for (r, row) in g.iter().enumerate() {
        let mut c = 0;
        while c < n {
            if row[c] == 1 {
                let start = c;
                while c < n && row[c] == 1 {
                    c += 1;
                }
                let w = c - start;
                rects.push_str(&format!(
                    r#"<rect x="{}" y="{}" width="{w}" height="1"/>"#,
                    start + quiet,
                    r + quiet
                ));
            } else {
                c += 1;
            }
        }
    }

    Some(format!(
        r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {total} {total}" width="256" height="256" shape-rendering="crispEdges"><rect width="{total}" height="{total}" fill="#ffffff"/><g fill="#000000">{rects}</g></svg>"##
    ))
}
