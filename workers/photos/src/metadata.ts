/**
 * What a photo file says beyond its pixels is removed before it is stored: phones write the GPS
 * position there, and for a private nest that is a map to it.
 *
 * The app sends clean JPEGs. This is for the versions before that, which passed HEIC and PNG on as
 * they were, and left whatever a JPEG had behind the end of the picture. Each function returns the clean
 * file, or null for one it cannot follow from start to end: such a file is refused, not stored on a guess.
 */

const SOI = 0xd8;
const EOI = 0xd9;
const SOS = 0xda;
const isRestart = (marker: number) => marker >= 0xd0 && marker <= 0xd7;

const ascii = (b: Uint8Array, at: number, length: number) => String.fromCharCode(...b.subarray(at, at + length));

function join(parts: Uint8Array[]): Uint8Array {
	const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
	let at = 0;
	for (const p of parts) {
		out.set(p, at);
		at += p.length;
	}
	return out;
}

/** Only the segments needed to draw the picture. The same rules as stripImageMetadata() in the app's ImageMetadata.kt. */
export function cleanJpeg(b: Uint8Array): Uint8Array | null {
	if (b[0] !== 0xff || b[1] !== SOI) return null;
	const parts = [b.subarray(0, 2)];
	let drawn = false;
	let i = 2;
	for (;;) {
		// A photo cut short still shows its upper part.
		if (drawn && i >= b.length - 1) return join([...parts, Uint8Array.of(0xff, EOI)]);
		if (b[i] !== 0xff) return null;
		const marker = b[i + 1];
		if (marker === 0xff) {
			i++; // padding
			continue;
		}
		if (marker === EOI) return drawn ? join([...parts, b.subarray(i, i + 2)]) : null;
		if (!(marker >= 0xc0) || marker === SOI || isRestart(marker)) return null;

		const length = (b[i + 2] << 8) | b[i + 3];
		let end = i + 2 + length;
		if (length < 2 || end > b.length) return null;
		const keep =
			marker === 0xe0 ? ascii(b, i + 4, 4) === 'JFIF'
			: marker === 0xe2 ? ascii(b, i + 4, 11) === 'ICC_PROFILE' // colours
			: marker === 0xee ? ascii(b, i + 4, 5) === 'Adobe' // colour transform
			: marker <= 0xdf; // tables, frame and scan headers
		if (marker === SOS) {
			drawn = true;
			// The compressed picture runs up to the next real marker. indexOf: megabytes, on a small CPU budget.
			for (;;) {
				end = b.indexOf(0xff, end);
				if (end < 0) end = b.length;
				if (end >= b.length - 1) break;
				const next = b[end + 1];
				if (next !== 0 && next !== 0xff && !isRestart(next)) break;
				end += next === 0xff ? 1 : 2;
			}
		}
		if (keep) parts.push(b.subarray(i, end));
		i = end;
	}
}

const PNG_KEEP = new Set(
	'IHDR PLTE IDAT IEND tRNS cHRM cICP gAMA iCCP sBIT sRGB bKGD pHYs acTL fcTL fdAT'.split(' '),
);

/** Only the chunks needed to draw the picture; text, EXIF and whatever follows the end go. */
export function cleanPng(b: Uint8Array): Uint8Array | null {
	const view = new DataView(b.buffer, b.byteOffset, b.byteLength);
	const parts = [b.subarray(0, 8)];
	for (let i = 8; i + 12 <= b.length; ) {
		const end = i + 12 + view.getUint32(i);
		if (end > b.length) return null;
		const type = ascii(b, i + 4, 4);
		if (PNG_KEEP.has(type)) parts.push(b.subarray(i, end));
		if (type === 'IEND') return join(parts);
		i = end;
	}
	return null;
}

interface Box {
	type: string;
	start: number;
	body: number;
	end: number;
}

function boxes(view: DataView, from: number, to: number): Box[] {
	const found: Box[] = [];
	for (let at = from; at < to; ) {
		let size = view.getUint32(at);
		let body = at + 8;
		if (size === 1) {
			size = Number(view.getBigUint64(at + 8));
			body = at + 16;
		} else if (size === 0) {
			size = to - at;
		}
		if (body > at + size || at + size > to) throw new RangeError('box');
		found.push({ type: String.fromCharCode(...[4, 5, 6, 7].map((n) => view.getUint8(at + n))), start: at, body, end: at + size });
		at += size;
	}
	return found;
}

const HEIF_KEEP = new Set(['ftyp', 'meta', 'mdat', 'free', 'skip']);
const META_KEEP = new Set(['hdlr', 'dinf', 'pitm', 'iinf', 'iref', 'iprp', 'idat', 'iloc', 'grpl', 'free', 'skip']);
/** Items that describe the picture; every other kind is a picture or a piece of one. */
const DESCRIPTIONS = new Set(['Exif', 'mime', 'uri ']);

/**
 * HEIC and its relatives point at their data by offset, so nothing is cut out: what isn't picture (EXIF,
 * XMP, a motion photo's video) is overwritten with zeros where it stands.
 */
export function cleanHeic(source: Uint8Array): Uint8Array | null {
	const b = source.slice();
	const view = new DataView(b.buffer);
	try {
		const top = boxes(view, 0, b.length);
		const metas = top.filter((x) => x.type === 'meta');
		if (metas.length !== 1) return null; // a video, for one, has none here
		const meta = boxes(view, metas[0].body + 4, metas[0].end);
		const only = (type: string) => {
			const [box, ...more] = meta.filter((x) => x.type === type);
			if (!box || more.length > 0) throw new RangeError(type);
			return box;
		};

		const described = new Set<number>();
		const info = only('iinf');
		for (const item of boxes(view, info.body + (view.getUint8(info.body) === 0 ? 6 : 8), info.end)) {
			const version = view.getUint8(item.body);
			if (item.type !== 'infe' || version < 2) return null;
			const id = version === 2 ? view.getUint16(item.body + 4) : view.getUint32(item.body + 4);
			if (DESCRIPTIONS.has(ascii(b, item.body + (version === 2 ? 8 : 10), 4))) described.add(id);
		}

		const place = only('iloc');
		const version = view.getUint8(place.body);
		if (version > 2) return null;
		let at = place.body + 4;
		const read = (bytes: number) => {
			let n = 0;
			for (; bytes > 0; bytes--) n = n * 256 + view.getUint8(at++);
			return n;
		};
		const sizes = read(2);
		const [offsetSize, lengthSize, baseSize, indexSize] = [sizes >> 12, (sizes >> 8) & 15, (sizes >> 4) & 15, version ? sizes & 15 : 0];
		const blank: [number, number][] = [];
		for (let items = read(version < 2 ? 2 : 4); items > 0; items--) {
			const wipe = described.delete(read(version < 2 ? 2 : 4));
			const from = version ? read(2) & 15 : 0;
			const elsewhere = read(2);
			const base = read(baseSize);
			for (let extents = read(2); extents > 0; extents--) {
				read(indexSize);
				const offset = base + read(offsetSize);
				const length = read(lengthSize);
				if (!wipe) continue;
				if (elsewhere !== 0 || from > 1 || length === 0) return null;
				const start = offset + (from === 1 ? only('idat').body : 0);
				if (start + length > b.length) return null;
				blank.push([start, start + length]);
			}
		}
		if (described.size > 0) return null; // it is somewhere, but the file doesn't say where

		for (const box of [...top.filter((x) => !HEIF_KEEP.has(x.type)), ...meta.filter((x) => !META_KEEP.has(x.type))]) {
			b.set([0x66, 0x72, 0x65, 0x65], box.start + 4); // "free"
			blank.push([box.body, box.end]);
		}
		for (const [start, end] of blank) b.fill(0, start, end);
		return b;
	} catch (e) {
		if (e instanceof RangeError) return null; // points outside the file
		throw e;
	}
}
