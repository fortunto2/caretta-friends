// What a photo says beyond its pixels never reaches the bucket. Synthetic pictures, made-up places.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { cleanHeic, cleanJpeg, cleanPng } from '../src/metadata.ts';

const text = (s: string) => new TextEncoder().encode(s);
const bytes = (...parts: (number[] | string | Uint8Array)[]) =>
	Uint8Array.from(parts.flatMap((p) => [...(typeof p === 'string' ? text(p) : p)]));
const has = (b: Uint8Array, s: string) => Buffer.from(b).includes(s);
const u32 = (n: number) => [n >>> 24, (n >> 16) & 255, (n >> 8) & 255, n & 255];

const segment = (marker: number, body: string) => bytes([0xff, marker, 0, body.length + 2], body);
const SCAN = bytes([0xff, 0xda, 0, 4, 1, 2, 9, 0xff, 0, 9, 0xff, 0xd3, 9]);
const END = [0xff, 0xd9];

test('a JPEG keeps what draws it and nothing else', () => {
	const kept = [segment(0xe0, 'JFIF.'), segment(0xe2, 'ICC_PROFILE.'), segment(0xee, 'Adobe.'), segment(0xdb, 'table')];
	const secret = [0xe1, 0xe2, 0xe3, 0xeb, 0xed, 0xef, 0xfe].map((m) => segment(m, 'place'));
	// Progressive pictures have tables between scans.
	const dirty = bytes([0xff, 0xd8], secret[0], ...kept, ...secret, [0xff], SCAN, secret[1], kept[3], SCAN, END, 'place');
	assert.deepEqual(cleanJpeg(dirty), bytes([0xff, 0xd8], ...kept, SCAN, kept[3], SCAN, END));
});

test('a JPEG cut short is finished, one that makes no sense is refused', () => {
	assert.deepEqual(cleanJpeg(bytes([0xff, 0xd8], SCAN, [0xff])), bytes([0xff, 0xd8], SCAN, END));
	assert.equal(cleanJpeg(bytes([0xff, 0xd8], 'place', SCAN, END)), null);
	assert.equal(cleanJpeg(bytes([0xff, 0xd8], [0xff, 0xe1, 9, 9], 'place')), null);
	assert.equal(cleanJpeg(bytes([0xff, 0xd8])), null);
});

const chunk = (type: string, body: string) => bytes(u32(body.length), type, body, [0, 0, 0, 0]);

test('a PNG keeps what draws it and nothing else', () => {
	const head = bytes([0x89], 'PNG', [13, 10, 26, 10]);
	const kept = ['IHDR', 'iCCP', 'IDAT'].map((t) => chunk(t, 'draw'));
	const secret = ['eXIf', 'tEXt', 'iTXt', 'zTXt', 'prVt'].map((t) => chunk(t, 'place'));
	const end = chunk('IEND', '');
	assert.deepEqual(cleanPng(bytes(head, kept[0], ...secret, kept[1], kept[2], end, 'place')), bytes(head, ...kept, end));
	assert.equal(cleanPng(bytes(head, ...kept)), null);
});

// 64x48, written by Apple's ImageIO with an EXIF position (10.5 N, 20.5 E), artist "exifmarker" and XMP.
const HEIC = new Uint8Array(
	Buffer.from(
		[
			'AAAAJGZ0eXBoZWljAAAAAG1pZjFNaVBybWlhZk1pSEJoZWljAAACCG1ldGEAAAAAAAAAIWhkbHIAAAAAAAAAAHBpY3QAAAAAAAAAAAAA',
			'AAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAAADnBpdG0AAAAAAAEAAABhaWluZgAAAAAAAwAAABVpbmZlAgAA',
			'AAABAABodmMxAAAAABVpbmZlAgAAAQACAABFeGlmAAAAAClpbmZlAgAAAQADAABtaW1lAGFwcGxpY2F0aW9uL3JkZit4bWwAAAAAKGly',
			'ZWYAAAAAAAAADmNkc2MAAgABAAEAAAAOY2RzYwADAAEAAQAAAOZpcHJwAAAAxWlwY28AAAATY29scm5jbHgAAgACAAaAAAAADGNsbGkA',
			'ywBAAAAAFGlzcGUAAAAAAAAAQAAAADAAAAAJaXJvdAMAAAAQcGl4aQAAAAADCAgIAAAAcWh2Y0MBA3AAAACwAAAAAAAe8AD8/fj4AAAL',
			'A6AAAQAXQAEMAf//A3AAAAMAsAAAAwAAAwAecCShAAEAI0IBAQNwAAADALAAAAMAAAMAHqAUIEHBjE4h7kWVTcCAgYAgogABAAlEAcBh',
			'cshAUyQAAAAZaXBtYQAAAAAAAAABAAEGgQIDBYaEAAAAOmlsb2MAAAAARAAAAwABAAAAAQAABIMAAABBAAIAAAABAAACPAAAAK4AAwAA',
			'AAEAAALqAAABmQAAAAFtZGF0AAAAAAAAApgAAAAGRXhpZgAATU0AKgAAAAgAAwESAAMAAAABAAYAAAE7AAIAAAALAAAAMoglAAQAAAAB',
			'AAAAPgAAAABleGlmbWFya2VyAAAABAABAAIAAAACTgAAAAACAAUAAAADAAAAdAADAAIAAAACRQAAAAAEAAUAAAADAAAAjAAAAAAAAAAK',
			'AAAAAQAAAB4AAAABAAAAAAAAAGQAAAAUAAAAAQAAAB4AAAABAAAAAAAAAGQ8eDp4bXBtZXRhIHhtbG5zOng9ImFkb2JlOm5zOm1ldGEv',
			'IiB4OnhtcHRrPSJYTVAgQ29yZSA2LjAuMCI+CiAgIDxyZGY6UkRGIHhtbG5zOnJkZj0iaHR0cDovL3d3dy53My5vcmcvMTk5OS8wMi8y',
			'Mi1yZGYtc3ludGF4LW5zIyI+CiAgICAgIDxyZGY6RGVzY3JpcHRpb24gcmRmOmFib3V0PSIiCiAgICAgICAgICAgIHhtbG5zOmRjPSJo',
			'dHRwOi8vcHVybC5vcmcvZGMvZWxlbWVudHMvMS4xLyI+CiAgICAgICAgIDxkYzpjcmVhdG9yPgogICAgICAgICAgICA8cmRmOlNlcT4K',
			'ICAgICAgICAgICAgICAgPHJkZjpsaT5leGlmbWFya2VyPC9yZGY6bGk+CiAgICAgICAgICAgIDwvcmRmOlNlcT4KICAgICAgICAgPC9k',
			'YzpjcmVhdG9yPgogICAgICA8L3JkZjpEZXNjcmlwdGlvbj4KICAgPC9yZGY6UkRGPgo8L3g6eG1wbWV0YT4KAAAAPSgBr6NbKrT/+nP/',
			'/X67LwIG8q+/0r1f3pP7lZ//BcP7+dVyAcXN/+Ah5D1qBv+q1oK2SkMk4/hxtv/k2TA=',
		].join(''),
		'base64',
	),
);
/** Where that file keeps its picture, from its own iloc box. */
const PICTURE = [0x483, 0x483 + 0x41] as const;

test('a HEIC loses its EXIF and XMP and keeps its picture where it was', () => {
	assert.ok(has(HEIC, 'exifmarker') && has(HEIC, 'xmpmeta'));
	const clean = cleanHeic(HEIC)!;
	assert.equal(clean.length, HEIC.length);
	assert.ok(!has(clean, 'exifmarker') && !has(clean, 'xmpmeta') && !has(clean, 'MM\0*'));
	assert.deepEqual(clean.subarray(...PICTURE), HEIC.subarray(...PICTURE));
	assert.deepEqual(clean.subarray(0, 0x230), HEIC.subarray(0, 0x230));
});

const box = (type: string, ...body: Uint8Array[]) => bytes(u32(8 + body.reduce((n, b) => n + b.length, 0)), type, ...body);

test('a video attached to a HEIC is wiped', () => {
	const clean = cleanHeic(bytes(HEIC, box('mpvd', text('place'))))!;
	assert.ok(!has(clean, 'place') && has(clean, 'free'));
	assert.deepEqual(clean.subarray(...PICTURE), HEIC.subarray(...PICTURE));
});

/** A HEIC skeleton with one Exif item, `iloc` as given, and an idat box inside meta. */
function skeleton(iloc: number[], version = 1) {
	const infe = box('infe', bytes([2, 0, 0, 0, 0, 7, 0, 0], 'Exif', [0]));
	return bytes(
		box('ftyp', text('heic')),
		box('meta', bytes([0, 0, 0, 0]), box('iinf', bytes([0, 0, 0, 0, 0, 1]), infe), box('iloc', bytes([version, 0, 0, 0], iloc)), box('idat', text('..place..'))),
	);
}

test('EXIF kept inside the header of a HEIC is found there', () => {
	const clean = cleanHeic(skeleton([0x44, 0, 0, 1, 0, 7, 0, 1, 0, 0, 0, 1, ...u32(2), ...u32(5)]))!;
	assert.ok(!has(clean, 'place') && has(clean, '..'));
});

test('a HEIC that does not say where its EXIF is, or that is no photo, is refused', () => {
	assert.equal(cleanHeic(skeleton([0x44, 0, 0, 0])), null, 'not listed');
	assert.equal(cleanHeic(skeleton([0x44, 0, 0, 1, 0, 7, 0, 1, 0, 0, 0, 1, ...u32(2), ...u32(5000)])), null, 'past the end');
	assert.equal(cleanHeic(skeleton([0x44, 0, 0, 1, 0, 7, 0, 2, 0, 0, 0, 1, ...u32(2), ...u32(5)])), null, 'inside another item');
	assert.equal(cleanHeic(HEIC.subarray(0, 700)), null, 'cut short');
	assert.equal(cleanHeic(bytes(box('ftyp', text('qt  ')), box('moov', text('place')))), null, 'a video');
});
