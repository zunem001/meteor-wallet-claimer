import test from 'node:test';
import assert from 'node:assert/strict';
import nodeCrypto from 'node:crypto';

const SECRET = 'unit-test-secret-key-for-crypto-tests';
const OTHER_SECRET = 'a-different-secret-key-for-crypto!!';
process.env.BOT_SECRET_KEY = SECRET;

const {
    encrypt,
    decrypt,
    requireSecretKey,
    isModernCiphertext,
    buildSecretAad,
    deriveWalletPassword,
    signBridgeRequest,
    verifyBridgeSignature,
    redactSecrets,
} = await import('../utils/crypto.js');

const quietly = (fn) => { const original = console.error; console.error = () => {}; try { return fn(); } finally { console.error = original; } };

// Runs fn with a different BOT_SECRET_KEY (or none) and always restores the original.
const withSecret = (value, fn) => {
    const original = process.env.BOT_SECRET_KEY;
    try {
        if (value === undefined) delete process.env.BOT_SECRET_KEY;
        else process.env.BOT_SECRET_KEY = value;
        return fn();
    } finally {
        if (original === undefined) delete process.env.BOT_SECRET_KEY;
        else process.env.BOT_SECRET_KEY = original;
    }
};

// Changes exactly one hex character so tampering is deterministic.
const flipHexChar = (hex, at = 0) => hex.slice(0, at) + (hex[at] === '0' ? '1' : '0') + hex.slice(at + 1);

const splitGcm = (ciphertext) => {
    const [version, scheme, ivHex, tagHex, ctHex] = ciphertext.split(':');
    assert.equal(version, 'v2');
    assert.equal(scheme, 'gcm');
    return { ivHex, tagHex, ctHex };
};
const joinGcm = ({ ivHex, tagHex, ctHex }) => `v2:gcm:${ivHex}:${tagHex}:${ctHex}`;

test('encrypt/decrypt round-trips plaintext, with and without AAD', () => {
    const aad = buildSecretAad('101', 'alice.near');
    for (const plaintext of ['ed25519:3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy', 'pässwörd ✓ unicode', '']) {
        assert.equal(decrypt(encrypt(plaintext)), plaintext);
        assert.equal(decrypt(encrypt(plaintext, aad), aad), plaintext);
    }
});

test('ciphertext uses the v2:gcm format with 12-byte IV, 16-byte tag, and random IVs', () => {
    const a = encrypt('same plaintext');
    const b = encrypt('same plaintext');
    assert.match(a, /^v2:gcm:[0-9a-f]{24}:[0-9a-f]{32}:[0-9a-f]+$/);
    assert.equal(isModernCiphertext(a), true);
    assert.notEqual(a, b); // random IV per encryption
    assert.equal(decrypt(a), 'same plaintext');
    assert.equal(decrypt(b), 'same plaintext');

    assert.equal(isModernCiphertext('abcd:efgh'), false);
    assert.equal(isModernCiphertext('v2:gcm:'), true); // prefix check only, by design
    assert.equal(isModernCiphertext(''), false);
    assert.equal(isModernCiphertext(null), false);
    assert.equal(isModernCiphertext(undefined), false);
});

test('buildSecretAad builds the canonical owner/account binding', () => {
    assert.equal(buildSecretAad('101', 'alice.near'), 'meteor:v2:101:alice.near');
    assert.equal(buildSecretAad(101, '  Alice.NEAR '), 'meteor:v2:101:alice.near'); // account trimmed + lowercased
    assert.equal(buildSecretAad(' 202 ', 'bob.near'), 'meteor:v2:202:bob.near'); // owner trimmed, case preserved
    assert.equal(buildSecretAad('', 'bob.near'), 'meteor:v2::bob.near');
    assert.equal(buildSecretAad('101', ''), 'meteor:v2:101:');
    assert.equal(buildSecretAad('', ''), '');
    assert.equal(buildSecretAad(null, null), '');
    assert.equal(buildSecretAad(undefined, undefined), '');
});

test('decryption is bound to the AAD: wrong owner or account is rejected', () => {
    const aad = buildSecretAad('101', 'alice.near');
    const cipher = encrypt('bound secret', aad);

    assert.equal(decrypt(cipher, aad), 'bound secret');
    assert.equal(decrypt(cipher, buildSecretAad('202', 'alice.near')), null); // different owner
    assert.equal(decrypt(cipher, buildSecretAad('101', 'bob.near')), null); // different account
    assert.equal(decrypt(cipher), null); // AAD omitted
    assert.equal(decrypt(cipher, ''), null);

    // A ciphertext created without AAD must not verify under one either.
    const unbound = encrypt('unbound secret');
    assert.equal(decrypt(unbound, aad), null);
    assert.equal(decrypt(unbound), 'unbound secret');

    // AAD normalization means a differently-cased account name still matches.
    assert.equal(decrypt(cipher, buildSecretAad('101', ' ALICE.NEAR ')), 'bound secret');
});

test('tampered IV, auth tag, or ciphertext is rejected', () => {
    const aad = buildSecretAad('101', 'alice.near');
    const parts = splitGcm(encrypt('tamper target', aad));

    assert.equal(decrypt(joinGcm({ ...parts, ctHex: flipHexChar(parts.ctHex) }), aad), null);
    assert.equal(decrypt(joinGcm({ ...parts, ctHex: flipHexChar(parts.ctHex, parts.ctHex.length - 1) }), aad), null);
    assert.equal(decrypt(joinGcm({ ...parts, tagHex: flipHexChar(parts.tagHex) }), aad), null);
    assert.equal(decrypt(joinGcm({ ...parts, ivHex: flipHexChar(parts.ivHex) }), aad), null);
    assert.equal(decrypt(joinGcm({ ...parts, ctHex: parts.ctHex.slice(0, -2) }), aad), null); // truncated

    // Sanity: the untouched original still decrypts.
    assert.equal(decrypt(joinGcm(parts), aad), 'tamper target');
});

test('a different BOT_SECRET_KEY cannot decrypt, and the key is read from the environment per call', () => {
    const aad = buildSecretAad('101', 'alice.near');
    const cipher = encrypt('key-bound secret', aad);

    withSecret(OTHER_SECRET, () => {
        assert.equal(decrypt(cipher, aad), null);
        assert.equal(decrypt(encrypt('other secret', aad), aad), 'other secret');
    });

    // Original key restored: the original ciphertext decrypts again.
    assert.equal(decrypt(cipher, aad), 'key-bound secret');
});

test('missing or too-short BOT_SECRET_KEY fails closed', () => {
    const cipher = encrypt('secret');

    withSecret(undefined, () => {
        assert.throws(() => requireSecretKey(), /BOT_SECRET_KEY is missing or too short/);
        assert.equal(quietly(() => encrypt('secret')), null);
        assert.equal(decrypt(cipher), null);
    });
    withSecret('too-short', () => {
        assert.throws(() => requireSecretKey(), /BOT_SECRET_KEY/);
        assert.equal(quietly(() => encrypt('secret')), null);
    });
    withSecret('1234567890abcdef', () => {
        assert.doesNotThrow(() => requireSecretKey()); // exactly 16 chars is accepted
    });
});

test('key derivation is stable: ciphertexts interoperate with an independent HKDF-SHA256 derivation', () => {
    // Re-derive the GCM key exactly as documented in utils/crypto.js and cross-check
    // in both directions, so any change to salt/info/master-key handling breaks here.
    const master = nodeCrypto.createHash('sha256').update(SECRET).digest();
    const key = Buffer.from(nodeCrypto.hkdfSync(
        'sha256',
        master,
        Buffer.from('meteor-wallet-claimer-v2-salt', 'utf8'),
        Buffer.from('vault-secret-aes-256-gcm', 'utf8'),
        32
    ));
    const aad = buildSecretAad('101', 'alice.near');

    // Module ciphertext -> manual decryption.
    const { ivHex, tagHex, ctHex } = splitGcm(encrypt('interop secret', aad));
    const decipher = nodeCrypto.createDecipheriv('aes-256-gcm', key, Buffer.from(ivHex, 'hex'), { authTagLength: 16 });
    decipher.setAAD(Buffer.from(aad, 'utf8'));
    decipher.setAuthTag(Buffer.from(tagHex, 'hex'));
    const manual = Buffer.concat([decipher.update(Buffer.from(ctHex, 'hex')), decipher.final()]);
    assert.equal(manual.toString('utf8'), 'interop secret');

    // Manual encryption -> module decryption.
    const iv = nodeCrypto.randomBytes(12);
    const cipher = nodeCrypto.createCipheriv('aes-256-gcm', key, iv, { authTagLength: 16 });
    cipher.setAAD(Buffer.from(aad, 'utf8'));
    const ct = Buffer.concat([cipher.update('interop secret', 'utf8'), cipher.final()]);
    const manualCiphertext = `v2:gcm:${iv.toString('hex')}:${cipher.getAuthTag().toString('hex')}:${ct.toString('hex')}`;
    assert.equal(decrypt(manualCiphertext, aad), 'interop secret');
});

test('deriveWalletPassword is deterministic and matches an independent HMAC computation', () => {
    const master = nodeCrypto.createHash('sha256').update(SECRET).digest();
    const expected = 'Mm1!' + nodeCrypto
        .createHmac('sha256', master)
        .update('meteor-wallet-session:main_meteor')
        .digest('base64url')
        .slice(0, 16);

    assert.equal(deriveWalletPassword('main_meteor'), expected);
    assert.equal(deriveWalletPassword('main_meteor'), deriveWalletPassword('main_meteor'));
    assert.equal(deriveWalletPassword('main_meteor').length, 20);
    assert.match(deriveWalletPassword('main_meteor'), /^Mm1![A-Za-z0-9_-]{16}$/);
    assert.notEqual(deriveWalletPassword('alt_meteor'), expected);
});

test('legacy AES-256-CBC ciphertexts still decrypt (read compatibility)', () => {
    // Build a legacy payload by hand, per the pre-v2 format: SHA-256(secret) key, <ivHex>:<ctHex>.
    const legacyKey = nodeCrypto.createHash('sha256').update(SECRET).digest();
    const iv = nodeCrypto.randomBytes(16);
    const cipher = nodeCrypto.createCipheriv('aes-256-cbc', legacyKey, iv);
    const ct = Buffer.concat([cipher.update('legacy secret', 'utf8'), cipher.final()]);
    const legacy = `${iv.toString('hex')}:${ct.toString('hex')}`;

    assert.equal(isModernCiphertext(legacy), false);
    assert.equal(decrypt(legacy), 'legacy secret');
    // The CBC path predates AAD, so the aad argument is ignored for legacy entries.
    assert.equal(decrypt(legacy, buildSecretAad('101', 'alice.near')), 'legacy secret');

    // A wrong master key must not recover the plaintext from a legacy entry.
    withSecret(OTHER_SECRET, () => {
        assert.notEqual(decrypt(legacy), 'legacy secret');
    });

    // Malformed legacy shapes are rejected.
    assert.equal(decrypt('abcd:efgh'), null); // IV is not 16 bytes
    assert.equal(decrypt('no-colon-in-this-string'), null);
});

test('malformed input is rejected cleanly instead of returning garbage', () => {
    assert.equal(decrypt(''), null);
    assert.equal(decrypt(null), null);
    assert.equal(decrypt(undefined), null);
    assert.equal(decrypt('invalid'), null);
    assert.equal(decrypt(12345), null);
    assert.equal(decrypt('v2:gcm:only-one-part'), null);
    assert.equal(decrypt('v2:gcm:zz:zz:zz'), null); // non-hex fields decode to empty buffers
    // Well-formed lengths but a tag that cannot verify.
    assert.equal(decrypt(`v2:gcm:${'aa'.repeat(12)}:${'bb'.repeat(16)}:${'cc'.repeat(8)}`), null);
    assert.equal(decrypt(`v2:gcm:${'aa'.repeat(12)}:${'bb'.repeat(16)}:`), null);
});

test('bridge request signing is canonical, deterministic, and verifiable', () => {
    const params = { method: 'post', path: '/api/accounts', timestamp: '1700000000000', nonce: 'abcdef1234567890', rawBody: '{"a":1}' };
    const sig = signBridgeRequest('bridge-secret-123456', params);

    assert.match(sig, /^[0-9a-f]{64}$/);
    assert.equal(signBridgeRequest('bridge-secret-123456', params), sig); // deterministic

    // Matches an independent HMAC over the documented canonical form (method uppercased).
    const bodyHash = nodeCrypto.createHash('sha256').update('{"a":1}').digest('hex');
    const expected = nodeCrypto
        .createHmac('sha256', 'bridge-secret-123456')
        .update(`POST\n/api/accounts\n1700000000000\nabcdef1234567890\n${bodyHash}`)
        .digest('hex');
    assert.equal(sig, expected);

    assert.equal(verifyBridgeSignature('bridge-secret-123456', params, sig), true);
    assert.equal(verifyBridgeSignature('bridge-secret-123456', params, sig.toUpperCase()), true);
    assert.equal(verifyBridgeSignature('bridge-secret-123456', { ...params, rawBody: '{"a":2}' }, sig), false);
    assert.equal(verifyBridgeSignature('bridge-secret-123456', { ...params, timestamp: '1700000000001' }, sig), false);
    assert.equal(verifyBridgeSignature('wrong-secret-1234567', params, sig), false);

    // Malformed provided signatures are rejected, never thrown on.
    assert.equal(verifyBridgeSignature('bridge-secret-123456', params, ''), false);
    assert.equal(verifyBridgeSignature('bridge-secret-123456', params, null), false);
    assert.equal(verifyBridgeSignature('bridge-secret-123456', params, 'not-hex'), false);
    assert.equal(verifyBridgeSignature('bridge-secret-123456', params, sig.slice(0, 63)), false);
});

test('redactSecrets scrubs private keys, bearer tokens, and mnemonic phrases', () => {
    assert.equal(
        redactSecrets('Failed with ed25519:3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy'),
        'Failed with ed25519:[REDACTED]'
    );
    assert.equal(redactSecrets('Authorization: Bearer supersecretvalue123'), 'Authorization: Bearer [REDACTED]');
    assert.equal(
        redactSecrets('seed: alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu'),
        'seed: [REDACTED_PHRASE]'
    );
    assert.equal(redactSecrets('an ordinary log line about alice.near'), 'an ordinary log line about alice.near');
    assert.equal(redactSecrets(null), '');
    assert.equal(redactSecrets(12345), '12345');
});
