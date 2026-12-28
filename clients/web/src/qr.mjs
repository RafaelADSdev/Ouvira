/**
 * Gerador minimalista de QR Code em SVG puro (Modo Byte, Nível L, versões 1..10, até ~270 bytes).
 * Zero dependências externas, 100% local/offline para exibir URLs seguras do Ouvira Connect.
 */

const GF_EXP = new Uint8Array(512);
const GF_LOG = new Uint8Array(256);
(() => {
  let x = 1;
  for (let i = 0; i < 255; i += 1) {
    GF_EXP[i] = x;
    GF_LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
  for (let i = 255; i < 512; i += 1) GF_EXP[i] = GF_EXP[i - 255];
})();

function gfMul(a, b) {
  if (a === 0 || b === 0) return 0;
  return GF_EXP[GF_LOG[a] + GF_LOG[b]];
}

function rsGeneratorPoly(degree) {
  let poly = [1];
  for (let i = 0; i < degree; i += 1) {
    const next = new Array(poly.length + 1).fill(0);
    for (let j = 0; j < poly.length; j += 1) {
      next[j] ^= poly[j];
      next[j + 1] ^= gfMul(poly[j], GF_EXP[i]);
    }
    poly = next;
  }
  return poly;
}

function rsEncode(data, ecCount) {
  const gen = rsGeneratorPoly(ecCount);
  const res = new Uint8Array(data.length + ecCount);
  res.set(data);
  for (let i = 0; i < data.length; i += 1) {
    const coef = res[i];
    if (coef !== 0) {
      for (let j = 1; j < gen.length; j += 1) {
        res[i + j] ^= gfMul(gen[j], coef);
      }
    }
  }
  return res.slice(data.length);
}

// Tabelas EC Nível L para versões 1..10: [dataCodewords, ecPerBlock, blocksG1, dataG1, blocksG2, dataG2, alignmentPositions]
const VERSION_L = {
  1: [19, 7, 1, 19, 0, 0, []],
  2: [34, 10, 1, 34, 0, 0, [6, 18]],
  3: [55, 15, 1, 55, 0, 0, [6, 22]],
  4: [80, 20, 1, 80, 0, 0, [6, 26]],
  5: [108, 26, 1, 108, 0, 0, [6, 30]],
  6: [136, 18, 2, 68, 0, 0, [6, 34]],
  7: [156, 20, 2, 78, 0, 0, [6, 22, 38]],
  8: [194, 24, 2, 97, 0, 0, [6, 24, 42]],
  9: [232, 30, 2, 116, 0, 0, [6, 26, 46]],
  10: [274, 18, 2, 68, 2, 69, [6, 28, 50]],
};

function chooseVersion(byteLen) {
  for (let v = 1; v <= 10; v += 1) {
    const cap = VERSION_L[v][0];
    const headerBits = 4 + (v < 10 ? 8 : 16);
    const needed = Math.ceil((headerBits + byteLen * 8 + 4) / 8);
    if (needed <= cap) return v;
  }
  return null;
}

function buildCodewords(bytes, version) {
  const [dataCap, ecPerBlock, b1, d1, b2, d2] = VERSION_L[version];
  const bits = [];
  const pushBits = (val, len) => {
    for (let i = len - 1; i >= 0; i -= 1) bits.push((val >>> i) & 1);
  };
  pushBits(0b0100, 4); // Modo Byte
  pushBits(bytes.length, version < 10 ? 8 : 16);
  for (const b of bytes) pushBits(b, 8);
  const maxBits = dataCap * 8;
  for (let i = 0; i < 4 && bits.length < maxBits; i += 1) bits.push(0);
  while (bits.length % 8 !== 0) bits.push(0);
  const data = new Uint8Array(dataCap);
  let idx = 0;
  for (let i = 0; i < bits.length; i += 8) {
    let val = 0;
    for (let k = 0; k < 8; k += 1) val = (val << 1) | bits[i + k];
    data[idx++] = val;
  }
  const pads = [0xec, 0x11];
  let p = 0;
  while (idx < dataCap) {
    data[idx++] = pads[p++ & 1];
  }

  const dataBlocks = [];
  const ecBlocks = [];
  let offset = 0;
  for (let i = 0; i < b1; i += 1) {
    const blk = data.slice(offset, offset + d1);
    offset += d1;
    dataBlocks.push(blk);
    ecBlocks.push(rsEncode(blk, ecPerBlock));
  }
  for (let i = 0; i < b2; i += 1) {
    const blk = data.slice(offset, offset + d2);
    offset += d2;
    dataBlocks.push(blk);
    ecBlocks.push(rsEncode(blk, ecPerBlock));
  }

  const out = [];
  const maxDataLen = Math.max(d1, d2);
  for (let i = 0; i < maxDataLen; i += 1) {
    for (const blk of dataBlocks) if (i < blk.length) out.push(blk[i]);
  }
  for (let i = 0; i < ecPerBlock; i += 1) {
    for (const blk of ecBlocks) if (i < blk.length) out.push(blk[i]);
  }
  return out;
}

function makeMatrix(version, codewords) {
  const size = version * 4 + 17;
  const grid = Array.from({ length: size }, () => new Int8Array(size).fill(-1));
  const reserved = Array.from({ length: size }, () => new Uint8Array(size));

  const setFixed = (r, c, val) => {
    if (r >= 0 && r < size && c >= 0 && c < size) {
      grid[r][c] = val ? 1 : 0;
      reserved[r][c] = 1;
    }
  };

  const drawFinder = (tr, tc) => {
    for (let r = -1; r <= 7; r += 1) {
      for (let c = -1; c <= 7; c += 1) {
        const inside = r >= 0 && r <= 6 && c >= 0 && c <= 6;
        const border = r === 0 || r === 6 || c === 0 || c === 6;
        const center = r >= 2 && r <= 4 && c >= 2 && c <= 4;
        setFixed(tr + r, tc + c, inside && (border || center));
      }
    }
  };
  drawFinder(0, 0);
  drawFinder(0, size - 7);
  drawFinder(size - 7, 0);

  for (let i = 8; i < size - 8; i += 1) {
    setFixed(6, i, i % 2 === 0);
    setFixed(i, 6, i % 2 === 0);
  }

  const align = VERSION_L[version][6];
  for (const r of align) {
    for (const c of align) {
      if (reserved[r][c]) continue;
      for (let dr = -2; dr <= 2; dr += 1) {
        for (let dc = -2; dc <= 2; dc += 1) {
          const on = Math.max(Math.abs(dr), Math.abs(dc)) !== 1;
          setFixed(r + dr, c + dc, on);
        }
      }
    }
  }

  // Reserva áreas de formato e módulo escuro
  setFixed(size - 8, 8, 1);
  for (let i = 0; i < 9; i += 1) {
    if (i !== 6) {
      reserved[8][i] = 1;
      reserved[i][8] = 1;
    }
  }
  for (let i = 0; i < 8; i += 1) {
    reserved[8][size - 1 - i] = 1;
    reserved[size - 1 - i][8] = 1;
  }
  if (version >= 7) {
    let vBits = version << 12;
    for (let i = 0; i < 6; i += 1) {
      if ((vBits >>> (17 - i)) & 1) vBits ^= 0x1f25 << (5 - i);
    }
    const verInfo = (version << 12) | vBits;
    for (let i = 0; i < 18; i += 1) {
      const bit = (verInfo >>> i) & 1;
      const a = Math.floor(i / 3);
      const b = size - 11 + (i % 3);
      setFixed(a, b, bit);
      setFixed(b, a, bit);
    }
  }

  // Escreve bits em zigue-zague com máscara 0 ((r + c) % 2 === 0)
  const cwBits = [];
  for (const cw of codewords) {
    for (let b = 7; b >= 0; b -= 1) cwBits.push((cw >>> b) & 1);
  }
  let bitIdx = 0;
  let upward = true;
  for (let col = size - 1; col > 0; col -= 2) {
    if (col === 6) col -= 1;
    for (let step = 0; step < size; step += 1) {
      const row = upward ? size - 1 - step : step;
      for (let dc = 0; dc < 2; dc += 1) {
        const c = col - dc;
        if (reserved[row][c]) continue;
        const bit = bitIdx < cwBits.length ? cwBits[bitIdx++] : 0;
        const masked = ((row + c) % 2 === 0) ? (bit ^ 1) : bit;
        grid[row][c] = masked;
      }
    }
    upward = !upward;
  }

  // Formato: Nível L (01) + Máscara 0 (000) -> 0b01000 => BCH + XOR 0x5412 = 0x77c4
  const fmt = 0x77c4;
  const fbit = (i) => (fmt >>> i) & 1;
  const coords1 = [
    [8, 0], [8, 1], [8, 2], [8, 3], [8, 4], [8, 5], [8, 7], [8, 8],
    [7, 8], [5, 8], [4, 8], [3, 8], [2, 8], [1, 8], [0, 8],
  ];
  const coords2 = [
    [size - 1, 8], [size - 2, 8], [size - 3, 8], [size - 4, 8], [size - 5, 8], [size - 6, 8], [size - 7, 8],
    [8, size - 8], [8, size - 7], [8, size - 6], [8, size - 5], [8, size - 4], [8, size - 3], [8, size - 2], [8, size - 1],
  ];
  for (let i = 0; i < 15; i += 1) {
    const bit = fbit(14 - i);
    grid[coords1[i][0]][coords1[i][1]] = bit;
    grid[coords2[i][0]][coords2[i][1]] = bit;
  }

  return grid;
}

export function renderQrSvg(text, { size = 180, fg = '#101016', bg = '#faf8ff' } = {}) {
  const bytes = new TextEncoder().encode(String(text ?? ''));
  const version = chooseVersion(bytes.length);
  if (!version) {
    return `<svg xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="0 0 100 100"><rect width="100" height="100" rx="12" fill="${bg}"/><text x="50" y="54" text-anchor="middle" font-size="9" fill="${fg}">URL longa demais</text></svg>`;
  }
  const codewords = buildCodewords(bytes, version);
  const grid = makeMatrix(version, codewords);
  const n = grid.length;
  const quiet = 3;
  const total = n + quiet * 2;
  const rects = [];
  for (let r = 0; r < n; r += 1) {
    for (let c = 0; c < n; c += 1) {
      if (grid[r][c] === 1) {
        rects.push(`M${c + quiet},${r + quiet}h1v1h-1z`);
      }
    }
  }
  return [
    `<svg xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="0 0 ${total} ${total}" shape-rendering="crispEdges" role="img" aria-label="QR Code de pareamento Ouvira">`,
    `<rect width="${total}" height="${total}" rx="2" fill="${bg}"/>`,
    `<path fill="${fg}" d="${rects.join('')}"/>`,
    '</svg>',
  ].join('');
}
