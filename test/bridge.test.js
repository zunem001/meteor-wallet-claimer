import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'crypto';
import { startBridgeServer } from '../utils/bridgeServer.js';
import { signBridgeRequest } from '../utils/crypto.js';

function signedHeaders(secret, method, path, rawBody = '', overrides = {}) {
    const timestamp = overrides.timestamp ?? String(Date.now());
    const nonce = overrides.nonce ?? crypto.randomBytes(12).toString('hex');
    const signature = overrides.signature ?? signBridgeRequest(secret, { method, path, timestamp, nonce, rawBody });
    const headers = {
        Authorization: `Bearer ${secret}`,
        'X-Timestamp': timestamp,
        'X-Nonce': nonce,
        'X-Signature': signature,
    };
    if (rawBody) headers['Content-Type'] = 'application/json';
    return headers;
}

test('bridgeServer enforces HMAC signing, replay protection, strict ownerId isolation, 3-wallet cap, and security headers', async () => {
    const triggered = [];
    let busy = false;
    const MAX = 3;
    const secret = 'super-secret-bridge-token-32bytes';
    const accounts = [
        { name: 'Alice 1', accountId: 'alice1.near', authType: 'session', addedBy: '101', encrypted: 'v2:gcm:x', encryptedPassword: 'iv:pw' },
    ];

    const bridge = await startBridgeServer({
        port: 0,
        host: '127.0.0.1',
        secret,
        requireOwnerId: true,
        requireSignature: true,
        getAccounts: () => accounts,
        isProcessing: () => busy,
        getClaimTime: (acc) => ((acc?.name || acc) === 'Alice 1' ? '2026-11-28T00:00:00.000Z' : false),
        maxWalletsPerUser: MAX,
        triggerAccount: async (acc) => {
            triggered.push(`${acc.addedBy}:${acc.name}`);
        },
        enrollAccount: async ({ ownerId, name, accountId, secret: cred }) => {
            const owned = accounts.filter((a) => String(a.addedBy ?? '') === ownerId);
            if (owned.length >= MAX) {
                throw Object.assign(new Error(`Max ${MAX} wallets per user`), { status: 403 });
            }
            const entry = { name, accountId, authType: 'key', addedBy: ownerId, encrypted: `enc:${cred}` };
            accounts.push(entry);
            return entry;
        },
        removeAccount: async ({ ownerId, accountId, name }) => {
            const idx = accounts.findIndex(
                (a) =>
                    String(a.addedBy ?? '') === ownerId &&
                    ((accountId && a.accountId === accountId) || (name && a.name === name))
            );
            if (idx < 0) throw Object.assign(new Error('Not found'), { status: 404 });
            const [removed] = accounts.splice(idx, 1);
            return removed;
        },
        onLog: () => {},
    });

    try {
        const base = `http://127.0.0.1:${bridge.port}`;
        const validSecret = 'ed25519:3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy3J98t1WpEZ73CNmQviecrn';

        // Rejects missing auth and unsigned bearer requests
        const unauth = await fetch(`${base}/api/health`);
        assert.equal(unauth.status, 401);
        assert.equal(unauth.headers.get('x-content-type-options'), 'nosniff');
        assert.equal(unauth.headers.get('x-frame-options'), 'DENY');
        assert.match(unauth.headers.get('cache-control') || '', /no-store/);

        const unsigned = await fetch(`${base}/api/accounts?ownerId=101`, {
            headers: { Authorization: `Bearer ${secret}` },
        });
        assert.equal(unsigned.status, 401);

        // Rejects expired timestamp
        const expired = await fetch(`${base}/api/health`, {
            headers: signedHeaders(secret, 'GET', '/api/health', '', { timestamp: String(Date.now() - 120_000) }),
        });
        assert.equal(expired.status, 401);

        // Rejects replayed nonce
        const fixedNonce = 'fixednonce1234567890';
        const firstHealth = await fetch(`${base}/api/health`, {
            headers: signedHeaders(secret, 'GET', '/api/health', '', { nonce: fixedNonce }),
        });
        assert.equal(firstHealth.status, 200);
        const healthBody = await firstHealth.json();
        assert.equal('processing' in healthBody, false); // never leaks other users' wallet names unscoped

        const replayHealth = await fetch(`${base}/api/health`, {
            headers: signedHeaders(secret, 'GET', '/api/health', '', { nonce: fixedNonce }),
        });
        assert.equal(replayHealth.status, 401);

        // Rejects missing or invalid ownerId
        assert.equal(
            (await fetch(`${base}/api/accounts`, { headers: signedHeaders(secret, 'GET', '/api/accounts') })).status,
            400
        );
        assert.equal(
            (await fetch(`${base}/api/accounts?ownerId=../root`, { headers: signedHeaders(secret, 'GET', '/api/accounts?ownerId=../root') })).status,
            400
        );

        // User 101 sees her own account without secret leakage; User 202 sees none
        const list101 = await (await fetch(`${base}/api/accounts?ownerId=101`, {
            headers: signedHeaders(secret, 'GET', '/api/accounts?ownerId=101'),
        })).json();
        assert.equal(list101.accounts.length, 1);
        assert.equal(list101.limit, 3);
        assert.equal('encrypted' in list101.accounts[0], false);
        assert.equal('encryptedPassword' in list101.accounts[0], false);

        const list202 = await (await fetch(`${base}/api/accounts?ownerId=202`, {
            headers: signedHeaders(secret, 'GET', '/api/accounts?ownerId=202'),
        })).json();
        assert.equal(list202.accounts.length, 0);

        // User 202 cannot trigger or delete User 101's wallet
        const body202 = JSON.stringify({ ownerId: '202', accountId: 'alice1.near' });
        assert.equal(
            (await fetch(`${base}/api/claim`, { method: 'POST', headers: signedHeaders(secret, 'POST', '/api/claim', body202), body: body202 })).status,
            404
        );
        assert.equal(
            (await fetch(`${base}/api/accounts`, { method: 'DELETE', headers: signedHeaders(secret, 'DELETE', '/api/accounts', body202), body: body202 })).status,
            404
        );

        // User 101 enrolls 2nd and 3rd wallets; 4th hits 403 cap
        for (const id of ['alice2.near', 'alice3.near']) {
            const raw = JSON.stringify({ ownerId: '101', name: id, accountId: id, secret: validSecret });
            const res = await fetch(`${base}/api/accounts`, {
                method: 'POST',
                headers: signedHeaders(secret, 'POST', '/api/accounts', raw),
                body: raw,
            });
            assert.equal(res.status, 201);
        }
        const fourthBody = JSON.stringify({ ownerId: '101', name: 'alice4.near', accountId: 'alice4.near', secret: validSecret });
        assert.equal(
            (await fetch(`${base}/api/accounts`, { method: 'POST', headers: signedHeaders(secret, 'POST', '/api/accounts', fourthBody), body: fourthBody })).status,
            403
        );

        // User 202 can enroll independently
        const bobBody = JSON.stringify({ ownerId: '202', name: 'Bob 1', accountId: 'bob1.near', secret: validSecret });
        assert.equal(
            (await fetch(`${base}/api/accounts`, { method: 'POST', headers: signedHeaders(secret, 'POST', '/api/accounts', bobBody), body: bobBody })).status,
            201
        );

        // User 101 deletes alice3.near and triggers claim on alice1.near
        const delBody = JSON.stringify({ ownerId: '101', accountId: 'alice3.near' });
        assert.equal(
            (await fetch(`${base}/api/accounts`, { method: 'DELETE', headers: signedHeaders(secret, 'DELETE', '/api/accounts', delBody), body: delBody })).status,
            200
        );
        busy = true;
        const claimUpper = JSON.stringify({ ownerId: '101', accountId: 'ALICE1.NEAR' });
        assert.equal(
            (await fetch(`${base}/api/claim`, { method: 'POST', headers: signedHeaders(secret, 'POST', '/api/claim', claimUpper), body: claimUpper })).status,
            409
        );
        busy = false;
        const claimBody = JSON.stringify({ ownerId: '101', accountId: 'alice1.near' });
        const ok = await fetch(`${base}/api/claim`, {
            method: 'POST',
            headers: signedHeaders(secret, 'POST', '/api/claim', claimBody),
            body: claimBody,
        });
        assert.equal(ok.status, 202);
        assert.deepEqual(triggered, ['101:Alice 1']);
    } finally {
        await bridge.close();
    }
});

test('bridgeServer locks out repeated failed auth attempts with HTTP 429', async () => {
    const bridge = await startBridgeServer({
        port: 0,
        host: '127.0.0.1',
        secret: 'another-strong-secret-key-1234',
        getAccounts: () => [],
        isProcessing: () => false,
        triggerAccount: async () => {},
        onLog: () => {},
    });
    try {
        const base = `http://127.0.0.1:${bridge.port}`;
        for (let i = 0; i < 5; i++) {
            const res = await fetch(`${base}/api/health`, { headers: { Authorization: 'Bearer wrong-secret' } });
            assert.equal(res.status, 401);
        }
        const locked = await fetch(`${base}/api/health`, {
            headers: { Authorization: 'Bearer another-strong-secret-key-1234' },
        });
        assert.equal(locked.status, 429);
    } finally {
        await bridge.close();
    }
});

test('bridgeServer requires HMAC signing by default; BRIDGE_REQUIRE_SIGNATURE=false is an explicit opt-out', async () => {
    const secret = 'default-signing-secret-123456';
    const baseOpts = {
        port: 0,
        host: '127.0.0.1',
        secret,
        getAccounts: () => [],
        isProcessing: () => false,
        triggerAccount: async () => {},
        onLog: () => {},
    };
    const prevEnv = process.env.BRIDGE_REQUIRE_SIGNATURE;

    // No requireSignature option passed: the server must fall back to the
    // BRIDGE_REQUIRE_SIGNATURE env semantics (required unless set to 'false').
    delete process.env.BRIDGE_REQUIRE_SIGNATURE;
    let bridge = await startBridgeServer({ ...baseOpts });
    try {
        const base = `http://127.0.0.1:${bridge.port}`;

        // (a) Unsigned bearer request is rejected by default
        const unsigned = await fetch(`${base}/api/health`, {
            headers: { Authorization: `Bearer ${secret}` },
        });
        assert.equal(unsigned.status, 401);

        // (b) Correctly signed request is accepted by default
        const signed = await fetch(`${base}/api/health`, {
            headers: signedHeaders(secret, 'GET', '/api/health'),
        });
        assert.equal(signed.status, 200);
        assert.equal((await signed.json()).signatureEnforced, true);
    } finally {
        await bridge.close();
    }

    // (c) Explicit opt-out: unsigned bearer request is accepted again
    process.env.BRIDGE_REQUIRE_SIGNATURE = 'false';
    bridge = await startBridgeServer({ ...baseOpts });
    try {
        const base = `http://127.0.0.1:${bridge.port}`;
        const unsigned = await fetch(`${base}/api/health`, {
            headers: { Authorization: `Bearer ${secret}` },
        });
        assert.equal(unsigned.status, 200);
        assert.equal((await unsigned.json()).signatureEnforced, false);
    } finally {
        await bridge.close();
        if (prevEnv === undefined) delete process.env.BRIDGE_REQUIRE_SIGNATURE;
        else process.env.BRIDGE_REQUIRE_SIGNATURE = prevEnv;
    }
});
