// Who may download a nest photo, and what of an upload is stored. No network, no R2: the database and the bucket are stubs.
import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import { before, beforeEach, test } from 'node:test';

// Error reporting is not under test, and its package is a local git dependency.
registerHooks({
	resolve: (name, context, next) =>
		name === 'superduper-site-kit/errors'
			? { url: 'data:text/javascript,export const withErrorReporting = (h) => h', shortCircuit: true }
			: next(name, context),
});

const FINDER = 'uid-finder';
const OTHER = 'uid-other';
const PHOTO = `${FINDER}/nest-1/photo-1.jpg`;
const LATER = `${FINDER}/nest-1/photo-2.jpg`;
const env = {
	SUPABASE_ISSUER: 'https://db.test/auth/v1',
	SUPABASE_JWKS_URL: 'https://db.test/jwks',
	SUPABASE_ANON_KEY: 'publishable',
	PHOTOS: {
		get: async () => ({ body: 'image', httpEtag: 'e', writeHttpMetadata() {} }),
		put: async (_: string, body: Uint8Array) => void stored.push(Buffer.from(body).toString('latin1')),
	},
};

let worker: { fetch(r: Request, e: unknown): Promise<Response> };
let keys: CryptoKeyPair;
let jwk: object;
let visible: boolean;
let down: boolean;
let stalled: '' | 'answer' | 'body';
let stored: string[];
let asked: { url: URL; headers: Headers }[];

const b64 = (v: string | ArrayBuffer) => Buffer.from(v as string).toString('base64url');
async function token(sub: string) {
	const body = `${b64(JSON.stringify({ alg: 'ES256', kid: 'k' }))}.${b64(
		JSON.stringify({ sub, role: 'authenticated', iss: env.SUPABASE_ISSUER, exp: Date.now() / 1000 + 60 }),
	)}`;
	const sig = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, keys.privateKey, new TextEncoder().encode(body));
	return `${body}.${b64(sig)}`;
}
async function ask(sub: string, key: string, method = 'GET', e: object = env, body?: Buffer) {
	const headers = { Authorization: `Bearer ${await token(sub)}` };
	return (await worker.fetch(new Request(`https://photos.test/o/${key}`, { method, headers, body }), e)).status;
}

before(async () => {
	keys = (await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify'])) as CryptoKeyPair;
	jwk = { ...(await crypto.subtle.exportKey('jwk', keys.publicKey)), kid: 'k' };
	globalThis.fetch = (async (input: string | URL, init?: RequestInit) => {
		if (String(input) === env.SUPABASE_JWKS_URL) return Response.json({ keys: [jwk] });
		asked.push({ url: new URL(input), headers: new Headers(init?.headers) });
		if (down) return new Response('', { status: 500 });
		if (stalled) {
			// Never answers by itself: only the caller's own deadline ends it, as with a real fetch.
			const cut = new Promise<never>((_, no) => init?.signal?.addEventListener('abort', () => no(init.signal!.reason)));
			if (stalled === 'answer') return cut;
			return new Response(new ReadableStream({ start: (c) => void cut.catch((e) => c.error(e)) }));
		}
		const payload = { photos: [{ remotePath: PHOTO }], updates: [{ photo: { remotePath: LATER } }] };
		return Response.json(visible ? [{ payload }] : []);
	}) as typeof fetch;
	worker = (await import('../src/index.ts')).default as unknown as typeof worker;
});
beforeEach(() => {
	visible = true;
	down = false;
	stalled = '';
	asked = [];
	stored = [];
});

test('a nest the caller cannot read hides its photos', async () => {
	visible = false;
	assert.equal(await ask(OTHER, PHOTO), 404);
	assert.equal(await ask(OTHER, PHOTO, 'HEAD'), 404);
});

test('a readable nest shares its photos, timeline ones too', async () => {
	assert.equal(await ask(OTHER, PHOTO), 200);
	assert.equal(await ask(OTHER, LATER, 'HEAD'), 200);
});

test('the database is asked as the caller, for that nest only', async () => {
	await ask(OTHER, PHOTO);
	const [{ url, headers }] = asked;
	assert.equal(url.origin + url.pathname, 'https://db.test/rest/v1/nests');
	assert.equal(url.searchParams.get('id'), 'eq.nest-1');
	assert.equal(url.searchParams.get('deleted_at'), 'is.null');
	assert.equal(JSON.parse(Buffer.from(headers.get('Authorization')!.split('.')[1], 'base64url').toString()).sub, OTHER);
	assert.equal(headers.get('apikey'), 'publishable');
});

test('a photo that is not on the readable nest is refused', async () => {
	assert.equal(await ask(OTHER, `${FINDER}/nest-1/photo-9.jpg`), 404);
	assert.equal(await ask(OTHER, `${FINDER}/nest-1/deep/photo-1.jpg`), 404);
});

test('the finder reads own photos even before the nest is synced', async () => {
	visible = false;
	assert.equal(await ask(FINDER, PHOTO), 200);
});

test('no answer from the database means no photo', async () => {
	down = true;
	assert.equal(await ask(OTHER, PHOTO), 503);
});

test('without the key nobody is let in on a guess, and the finder is not locked out', async () => {
	const keyless = { ...env, SUPABASE_ANON_KEY: undefined };
	assert.equal(await ask(OTHER, PHOTO, 'GET', keyless), 503);
	assert.equal(await ask(FINDER, PHOTO, 'GET', keyless), 200);
	assert.equal(asked.length, 0);
});

test('a stalled database is given up on', { timeout: 5_000 }, async (t) => {
	const real = AbortSignal.timeout;
	const limits: number[] = [];
	t.mock.method(AbortSignal, 'timeout', (ms: number) => {
		limits.push(ms);
		return real.call(AbortSignal, 20);
	});
	const alive = setInterval(() => {}, 1_000); // Node lets go of a process that only waits for such a deadline.
	t.after(() => clearInterval(alive));
	for (stalled of ['answer', 'body'] as const) assert.equal(await ask(OTHER, PHOTO), 503);
	assert.deepEqual(limits, [5_000, 5_000]);
});

test('an upload is stored without its metadata, or not at all', async () => {
	const upload = (body: string) => ask(FINDER, PHOTO, 'PUT', env, Buffer.from(body, 'latin1'));
	const scan = '\xff\xda\x00\x02pixels\xff\xd9';
	assert.equal(await upload(`\xff\xd8\xff\xe1\x00\x07place${scan}place`), 201);
	assert.deepEqual(stored, [`\xff\xd8${scan}`]);
	assert.equal(await upload('\xff\xd8\xff\xe1\xff\xffplace'), 415);
	assert.equal(await upload('\x00\x00\x00\x10ftypheicplace...'), 415);
	assert.equal(stored.length, 1);
});
