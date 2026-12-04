// Hardened authenticated HTTP bridge allowing the Telegram Serverless Mini App to manage & trigger claims.
// Security controls: timing-safe Bearer auth, HMAC-SHA256 request signing + timestamp/nonce replay protection,
// brute-force auth lockout, per-IP and per-owner rate limiting, strict ownerId isolation, and secret redaction.
import http from 'http';
import crypto from 'crypto';
import { redactSecrets, verifyBridgeSignature } from './crypto.js';

const SECURITY_HEADERS = {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store, no-cache, must-revalidate',
    Pragma: 'no-cache',
    'X-Content-Type-Options': 'nosniff',
    'X-Frame-Options': 'DENY',
    'Referrer-Policy': 'no-referrer',
};

const VALID_SEED_WORD_COUNTS = new Set([12, 15, 18, 21, 24]);
const OWNER_ID_RE = /^\d{1,20}$/;
const NEAR_ID_RE = /^(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64})$/;

const MAX_CLOCK_SKEW_MS = 60_000;
const NONCE_TTL_MS = 120_000;
const MAX_NONCE_CACHE = 4096;

function sendJson(res, status, data) {
    res.writeHead(status, SECURITY_HEADERS);
    res.end(JSON.stringify(data));
}

function getClientIp(req) {
    const fwd = req.headers['x-forwarded-for'];
    if (typeof fwd === 'string' && fwd.trim()) {
        return fwd.split(',')[0].trim();
    }
    return req.socket?.remoteAddress || 'unknown';
}

function isBearerAuthorized(req, secret) {
    if (!secret) return false;
    const header = String(req.headers.authorization || '');
    if (!header.startsWith('Bearer ')) return false;
    const token = header.slice(7).trim();
    if (!token) return false;
    const expectedHash = crypto.createHash('sha256').update(String(secret)).digest();
    const actualHash = crypto.createHash('sha256').update(token).digest();
    return crypto.timingSafeEqual(expectedHash, actualHash);
}

function readRawBody(req, limitBytes = 16384) {
    return new Promise((resolve, reject) => {
        let size = 0;
        const chunks = [];
        req.on('data', (chunk) => {
            size += chunk.length;
            if (size > limitBytes) {
                reject(Object.assign(new Error('Request body too large'), { status: 413 }));
                req.destroy();
                return;
            }
            chunks.push(chunk);
        });
        req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
        req.on('error', reject);
    });
}

function parseJsonBody(raw) {
    const trimmed = String(raw || '').trim();
    if (!trimmed) return {};
    try {
        const parsed = JSON.parse(trimmed);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
            throw Object.assign(new Error('JSON body must be an object'), { status: 400 });
        }
        return parsed;
    } catch (err) {
        if (err.status) throw err;
        throw Object.assign(new Error('Invalid JSON body'), { status: 400 });
    }
}

export function isValidSecretCredential(secret) {
    const trimmed = String(secret || '').trim();
    if (!trimmed || Buffer.byteLength(trimmed, 'utf8') > 512) return false;
    const words = trimmed.split(/\s+/);
    if (VALID_SEED_WORD_COUNTS.has(words.length)) {
        return words.every((w) => /^[a-z]{2,12}$/i.test(w));
    }
    return /^(?:ed25519:)?[1-9A-HJ-NP-Za-km-z]{40,120}$/.test(trimmed);
}

function parseOwnerId(val) {
    if (val === undefined || val === null || String(val).trim() === '') return null;
    const s = String(val).trim();
    if (!OWNER_ID_RE.test(s)) {
        throw Object.assign(new Error('Invalid ownerId format'), { status: 400 });
    }
    return s;
}

const matchesOwner = (account, ownerId) =>
    ownerId === null || String(account.addedBy ?? '') === ownerId;

function createSlidingWindowLimiter(maxRequests, windowMs) {
    const buckets = new Map();
    return function check(key, now = Date.now()) {
        let entry = buckets.get(key);
        if (!entry || now - entry.windowStart >= windowMs) {
            entry = { count: 0, windowStart: now };
        }
        entry.count += 1;
        buckets.set(key, entry);
        if (buckets.size > 2048) {
            for (const [k, v] of buckets) {
                if (now - v.windowStart >= windowMs) buckets.delete(k);
            }
        }
        return entry.count <= maxRequests;
    };
}

export function startBridgeServer({
    port = 8787,
    host = '127.0.0.1',
    secret,
    getAccounts,
    isProcessing,
    triggerAccount,
    getClaimTime = () => false,
    enrollAccount = null,
    removeAccount = null,
    maxWalletsPerUser = 3,
    requireOwnerId = false,
    requireSignature = process.env.BRIDGE_REQUIRE_SIGNATURE !== 'false',
    rateLimitPerMin = 60,
    mutateLimitPerMin = 15,
    onLog = console.log,
}) {
    if (!secret || String(secret).trim().length < 16) {
        throw new Error('BRIDGE_SECRET (minimum 16 characters) is required when starting bridge server');
    }

    if (!requireSignature) {
        console.warn(
            '⚠️  WARNING: Bridge request signing is DISABLED (BRIDGE_REQUIRE_SIGNATURE=false). ' +
            'Requests are authenticated by the Bearer token only — keep the bridge bound to localhost ' +
            'and reach it only through an SSH tunnel.'
        );
    }

    const ipLimiter = createSlidingWindowLimiter(rateLimitPerMin, 60_000);
    const ownerMutateLimiter = createSlidingWindowLimiter(mutateLimitPerMin, 60_000);
    const failedAuthByIp = new Map();
    const usedNonces = new Map();

    function pruneNonces(now) {
        if (usedNonces.size <= MAX_NONCE_CACHE / 2) return;
        for (const [k, exp] of usedNonces) {
            if (exp <= now) usedNonces.delete(k);
        }
        if (usedNonces.size > MAX_NONCE_CACHE) {
            usedNonces.clear();
        }
    }

    function isLockedOut(ip, now = Date.now()) {
        const entry = failedAuthByIp.get(ip);
        if (!entry) return false;
        if (entry.lockUntil && now < entry.lockUntil) return true;
        if (now - entry.lastAt > 300_000) failedAuthByIp.delete(ip);
        return false;
    }

    function recordAuthFailure(ip, now = Date.now()) {
        const prev = failedAuthByIp.get(ip) || { count: 0, lastAt: now, lockUntil: 0 };
        const count = now - prev.lastAt > 300_000 ? 1 : prev.count + 1;
        const lockUntil = count >= 5 ? now + 300_000 : 0;
        failedAuthByIp.set(ip, { count, lastAt: now, lockUntil });
    }

    function clearAuthFailure(ip) {
        failedAuthByIp.delete(ip);
    }

    function verifyHmacHeaders(req, pathWithQuery, rawBody) {
        const sig = req.headers['x-signature'];
        const tsRaw = req.headers['x-timestamp'];
        const nonce = req.headers['x-nonce'];
        const anyPresent = Boolean(sig || tsRaw || nonce);

        if (!anyPresent) {
            if (requireSignature) {
                return { ok: false, reason: 'Missing request signature headers' };
            }
            return { ok: true };
        }

        if (!sig || !tsRaw || !nonce) {
            return { ok: false, reason: 'Incomplete request signature headers' };
        }

        const now = Date.now();
        const ts = Number(tsRaw);
        if (!Number.isFinite(ts) || Math.abs(now - ts) > MAX_CLOCK_SKEW_MS) {
            return { ok: false, reason: 'Request timestamp expired or invalid' };
        }

        const nonceStr = String(nonce).trim();
        if (!/^[a-zA-Z0-9_-]{12,64}$/.test(nonceStr)) {
            return { ok: false, reason: 'Invalid request nonce' };
        }
        pruneNonces(now);
        const existingExp = usedNonces.get(nonceStr);
        if (existingExp && existingExp > now) {
            return { ok: false, reason: 'Replayed request nonce detected' };
        }

        const valid = verifyBridgeSignature(
            secret,
            {
                method: req.method,
                path: pathWithQuery,
                timestamp: String(tsRaw),
                nonce: nonceStr,
                rawBody,
            },
            String(sig)
        );
        if (!valid) {
            return { ok: false, reason: 'Invalid request signature' };
        }

        usedNonces.set(nonceStr, now + NONCE_TTL_MS);
        return { ok: true };
    }

    const server = http.createServer(async (req, res) => {
        const ip = getClientIp(req);
        try {
            if (isLockedOut(ip)) {
                sendJson(res, 429, { error: 'Too many failed authentication attempts. Try again later.' });
                return;
            }

            if (!ipLimiter(ip)) {
                sendJson(res, 429, { error: 'Rate limit exceeded. Slow down and try again.' });
                return;
            }

            if (!isBearerAuthorized(req, secret)) {
                recordAuthFailure(ip);
                sendJson(res, 401, { error: 'Unauthorized' });
                return;
            }

            const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
            const pathWithQuery = `${url.pathname}${url.search}`;
            const isBodyMethod = req.method === 'POST' || req.method === 'DELETE' || req.method === 'PUT';
            const rawBody = isBodyMethod ? await readRawBody(req) : '';

            if (isBodyMethod && rawBody.trim() && !String(req.headers['content-type'] || '').toLowerCase().includes('application/json')) {
                sendJson(res, 415, { error: 'Content-Type must be application/json' });
                return;
            }

            const sigCheck = verifyHmacHeaders(req, pathWithQuery, rawBody);
            if (!sigCheck.ok) {
                recordAuthFailure(ip);
                sendJson(res, 401, { error: sigCheck.reason });
                return;
            }
            clearAuthFailure(ip);

            if (req.method === 'GET' && url.pathname === '/api/health') {
                const ownerId = parseOwnerId(url.searchParams.get('ownerId'));
                const allAccounts = getAccounts();
                if (ownerId !== null) {
                    const owned = allAccounts.filter((a) => matchesOwner(a, ownerId));
                    sendJson(res, 200, {
                        ok: true,
                        status: 'online',
                        accounts: owned.length,
                        processing: owned.filter((a) => isProcessing(a)).map((a) => a.name),
                        limit: maxWalletsPerUser,
                        signatureEnforced: requireSignature,
                        now: Date.now(),
                    });
                } else {
                    // Never expose other users' account names on an unscoped health ping.
                    sendJson(res, 200, {
                        ok: true,
                        status: 'online',
                        accounts: requireOwnerId ? undefined : allAccounts.length,
                        limit: maxWalletsPerUser,
                        signatureEnforced: requireSignature,
                        now: Date.now(),
                    });
                }
                return;
            }

            if (req.method === 'GET' && url.pathname === '/api/accounts') {
                const ownerId = parseOwnerId(url.searchParams.get('ownerId'));
                if (requireOwnerId && ownerId === null) {
                    sendJson(res, 400, { error: 'ownerId query parameter is required' });
                    return;
                }
                const filtered = getAccounts().filter((a) => matchesOwner(a, ownerId));
                const accounts = filtered.map((a) => ({
                    name: a.name,
                    accountId: a.accountId || null,
                    authType: a.authType || 'key',
                    nextClaimAt: getClaimTime(a) || null,
                    processing: isProcessing(a),
                }));
                sendJson(res, 200, { ok: true, accounts, limit: maxWalletsPerUser });
                return;
            }

            if (req.method === 'POST' && url.pathname === '/api/accounts') {
                if (!enrollAccount) {
                    sendJson(res, 501, { error: 'Account enrollment not enabled on this worker' });
                    return;
                }
                const body = parseJsonBody(rawBody);
                const ownerId = parseOwnerId(body?.ownerId);
                if (requireOwnerId && ownerId === null) {
                    sendJson(res, 400, { error: 'ownerId is required' });
                    return;
                }
                if (ownerId && !ownerMutateLimiter(`mut:${ownerId}`)) {
                    sendJson(res, 429, { error: 'Too many wallet updates. Please wait a minute.' });
                    return;
                }

                const accountId = body?.accountId ? String(body.accountId).trim().toLowerCase() : null;
                const name = String(body?.name || accountId || '').trim();
                const cred = String(body?.secret || '').trim();

                if (accountId && !NEAR_ID_RE.test(accountId)) {
                    sendJson(res, 400, { error: 'Invalid NEAR account ID format' });
                    return;
                }
                if (!name || Buffer.byteLength(name) > 48) {
                    sendJson(res, 400, { error: 'Name must be 1 to 48 bytes' });
                    return;
                }
                if (!isValidSecretCredential(cred)) {
                    sendJson(res, 400, { error: 'Provide a valid NEAR private key (ed25519:...) or 12/24-word seed phrase' });
                    return;
                }

                const result = await enrollAccount({ ownerId, name, accountId, secret: cred });
                sendJson(res, 201, {
                    ok: true,
                    account: {
                        name: result.name,
                        accountId: result.accountId || null,
                        authType: result.authType || 'key',
                    },
                    message: `Auto-claim enabled for ${result.name}`,
                });
                return;
            }

            if (req.method === 'DELETE' && url.pathname === '/api/accounts') {
                if (!removeAccount) {
                    sendJson(res, 501, { error: 'Account removal not enabled on this worker' });
                    return;
                }
                const body = parseJsonBody(rawBody);
                const ownerId = parseOwnerId(body?.ownerId ?? url.searchParams.get('ownerId'));
                if (requireOwnerId && ownerId === null) {
                    sendJson(res, 400, { error: 'ownerId is required' });
                    return;
                }
                if (ownerId && !ownerMutateLimiter(`mut:${ownerId}`)) {
                    sendJson(res, 429, { error: 'Too many wallet updates. Please wait a minute.' });
                    return;
                }

                const reqAccountId = (body?.accountId || url.searchParams.get('accountId') || '').trim().toLowerCase() || null;
                const reqName = (body?.name || url.searchParams.get('name') || '').trim() || null;
                if (!reqAccountId && !reqName) {
                    sendJson(res, 400, { error: 'Provide accountId or name' });
                    return;
                }
                const result = await removeAccount({ ownerId, accountId: reqAccountId, name: reqName });
                sendJson(res, 200, { ok: true, removed: true, name: result?.name || reqName || reqAccountId });
                return;
            }

            if (req.method === 'POST' && url.pathname === '/api/claim') {
                const body = parseJsonBody(rawBody);
                const ownerId = parseOwnerId(body?.ownerId);
                if (requireOwnerId && ownerId === null) {
                    sendJson(res, 400, { error: 'ownerId is required' });
                    return;
                }
                if (ownerId && !ownerMutateLimiter(`claim:${ownerId}`)) {
                    sendJson(res, 429, { error: 'Too many manual claim triggers. Please wait a minute.' });
                    return;
                }

                const reqAccountId = body?.accountId ? String(body.accountId).trim().toLowerCase() : null;
                const reqName = body?.name ? String(body.name).trim() : null;

                if (!reqAccountId && !reqName) {
                    sendJson(res, 400, { error: 'Provide accountId or name' });
                    return;
                }

                const accounts = getAccounts().filter((a) => matchesOwner(a, ownerId));
                const match = accounts.find(
                    (a) =>
                        (reqAccountId && a.accountId?.toLowerCase() === reqAccountId) ||
                        (reqName && a.name === reqName)
                );
                if (!match) {
                    sendJson(res, 404, { error: 'Account not found on this worker' });
                    return;
                }

                if (isProcessing(match)) {
                    sendJson(res, 409, { error: `Account "${match.name}" is already being processed` });
                    return;
                }

                Promise.resolve(triggerAccount(match)).catch((err) => {
                    onLog(`Bridge claim error for ${match.name}: ${redactSecrets(err.message)}`);
                });

                sendJson(res, 202, {
                    ok: true,
                    status: 'triggered',
                    account: match.name,
                    accountId: match.accountId || null,
                    message: `Triggered claim check for ${match.name}`,
                });
                return;
            }

            sendJson(res, 404, { error: 'Not found' });
        } catch (error) {
            sendJson(res, error.status || 500, { error: redactSecrets(error.message || 'Internal error') });
        }
    });

    server.requestTimeout = 15_000;
    server.headersTimeout = 10_000;
    server.keepAliveTimeout = 5_000;

    return new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(Number(port), host, () => {
            server.removeListener('error', reject);
            const addr = server.address();
            const boundPort = typeof addr === 'object' && addr ? addr.port : Number(port);
            onLog(`🌉 Bridge API listening on http://${host}:${boundPort}`);
            resolve({
                server,
                port: boundPort,
                close: () => new Promise((done) => server.close(() => done())),
            });
        });
    });
}
