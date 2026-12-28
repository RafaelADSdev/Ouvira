export const COVER_MAX_BYTES = 512 * 1024;
const MAX_DIMENSION = 4096;
const STORE = 'covers';
const COVER_DATA = /^data:image\/(?:png|jpeg|webp);base64,[A-Za-z0-9+/]+={0,2}$/;

function imageType(bytes) {
  const starts = (signature, offset = 0) => signature.every((byte, index) => bytes[offset + index] === byte);
  if (starts([137, 80, 78, 71, 13, 10, 26, 10])) return 'image/png';
  if (starts([255, 216, 255])) return 'image/jpeg';
  if (starts([82, 73, 70, 70]) && starts([87, 69, 66, 80], 8)) return 'image/webp';
  return null;
}

function jpegSize(bytes, view) {
  const frameMarkers = [0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf];
  let offset = 2;
  while (offset < bytes.length && bytes[offset] === 0xff) {
    while (bytes[offset] === 0xff) offset += 1;
    const marker = bytes[offset++];
    if (marker === 0xda || marker === 0xd9 || offset + 2 > bytes.length) break;
    if (marker === 0x01 || (marker >= 0xd0 && marker <= 0xd7)) continue;
    const length = view.getUint16(offset);
    if (length < 2 || offset + length > bytes.length) break;
    if (frameMarkers.includes(marker) && length >= 7) {
      return [view.getUint16(offset + 5), view.getUint16(offset + 3)];
    }
    offset += length;
  }
  return [];
}

function webpSize(bytes, view) {
  if (bytes.length < 25) return [];
  const chunk = String.fromCharCode(...bytes.subarray(12, 16));
  const size = view.getUint32(16, true);
  if (size > bytes.length - 20) return [];
  if (chunk === 'VP8X' && size >= 10) {
    const uint24 = (offset) => bytes[offset] + (bytes[offset + 1] << 8) + (bytes[offset + 2] << 16);
    return [uint24(24) + 1, uint24(27) + 1];
  }
  if (chunk === 'VP8L' && size >= 5 && bytes[20] === 0x2f) {
    const dimensions = view.getUint32(21, true);
    return [(dimensions & 0x3fff) + 1, ((dimensions >>> 14) & 0x3fff) + 1];
  }
  if (chunk === 'VP8 ' && size >= 10 && bytes[23] === 0x9d && bytes[24] === 1 && bytes[25] === 0x2a) {
    return [view.getUint16(26, true) & 0x3fff, view.getUint16(28, true) & 0x3fff];
  }
  return [];
}

function headerSize(bytes, type) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  if (type === 'image/jpeg') return jpegSize(bytes, view);
  if (type === 'image/webp') return webpSize(bytes, view);
  if (bytes.length >= 24 && view.getUint32(8) === 13 && view.getUint32(12) === 0x49484452) {
    return [view.getUint32(16), view.getUint32(20)];
  }
  return [];
}

function checkDimensions(width, height) {
  if (!(width > 0 && height > 0 && width <= MAX_DIMENSION && height <= MAX_DIMENSION)) {
    throw new Error('Use uma imagem válida de até 4096 × 4096 pixels.');
  }
}

export async function readCoverFile(file, decode = globalThis.createImageBitmap) {
  if (!file || file.size <= 0 || file.size > COVER_MAX_BYTES) {
    throw new Error('Escolha uma imagem de até 512 KiB.');
  }
  const buffer = await file.arrayBuffer();
  const bytes = new Uint8Array(buffer);
  const type = imageType(bytes);
  if (!type || (file.type && file.type !== type && file.type !== 'application/octet-stream')) {
    throw new Error('Escolha um arquivo JPEG, PNG ou WebP válido.');
  }
  checkDimensions(...headerSize(bytes, type));
  let image;
  try {
    image = await decode(new Blob([bytes], { type }));
  } catch {
    throw new Error('O navegador não conseguiu ler a imagem.');
  }
  const { width, height } = image;
  image.close();
  checkDimensions(width, height);

  let binary = '';
  for (let offset = 0; offset < bytes.length; offset += 8192) {
    binary += String.fromCharCode(...bytes.subarray(offset, offset + 8192));
  }
  return `data:${type};base64,${btoa(binary)}`;
}

function openArtworkDb() {
  return new Promise((resolve, reject) => {
    let idb;
    try {
      idb = typeof indexedDB !== 'undefined' ? indexedDB : null;
    } catch (err) {
      reject(err);
      return;
    }
    if (!idb || typeof idb.open !== 'function') {
      reject(new Error('IndexedDB indisponível neste navegador.'));
      return;
    }
    try {
      const request = idb.open('ouvira-web-library-artwork', 1);
      request.onupgradeneeded = () => {
        const covers = request.result.createObjectStore(STORE, { keyPath: ['scope', 'id'] });
        covers.createIndex('scope', 'scope');
      };
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    } catch (err) {
      reject(err);
    }
  });
}

async function artworkTransaction(mode, operation, revalidate) {
  const database = await openArtworkDb();
  try {
    revalidate?.();
    return await new Promise((resolve, reject) => {
      const transaction = database.transaction(STORE, mode);
      const request = operation(transaction.objectStore(STORE));
      transaction.oncomplete = () => resolve(request.result);
      transaction.onabort = () => reject(transaction.error);
    });
  } finally {
    database.close();
  }
}

export async function loadLibraryArtwork(scope) {
  const rows = await artworkTransaction('readonly', (covers) => covers.index('scope').getAll(scope));
  return new Map(rows.filter(({ data }) => COVER_DATA.test(data)).map(({ id, data }) => [id, data]));
}

export function saveLibraryArtwork(scope, id, data, revalidate) {
  return artworkTransaction('readwrite', (covers) => data === null
    ? covers.delete([scope, id])
    : covers.put({ scope, id, data }), revalidate);
}
