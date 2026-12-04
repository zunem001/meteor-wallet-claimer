package app.meteorclaimer.moon.engine

import org.json.JSONObject

object HotAutomationJs {
    fun buildVerifySessionScript(): String = """
(function() {
    try {
        var host = String(location.hostname || '').toLowerCase();
        var path = String(location.pathname || '');
        var text = (document.body && document.body.innerText) ? document.body.innerText : '';
        var nearRe = /^(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64})$/i;
        var keyPrefixRe = /^(?:tg:\d+:)?([a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64}):/i;

        var accounts = [];
        var hasEncrypted = false;
        try {
            for (var i = 0; i < localStorage.length; i++) {
                var k = String(localStorage.key(i) || '');
                if (/^device:[^:]+:encrypted$/i.test(k) || k === 'encrypted') {
                    var v = localStorage.getItem(k);
                    if (v && v.length > 20 && v !== 'null') hasEncrypted = true;
                }
                var m = k.match(keyPrefixRe);
                if (m && m[1]) {
                    var id = m[1].toLowerCase();
                    if (accounts.indexOf(id) === -1) accounts.push(id);
                }
            }
        } catch (e) {}

        var hasSetupUi = path.indexOf('/auth') === 0 ||
            /Create\s+(?:new\s+)?(?:wallet|account)|Import\s+(?:existing\s+)?account|Add\s+account|Welcome\s+to\s+HOT\s+Wallet|Import\s+with\s+HOT\s+Wallet\s+QR|Seed\s+or\s+private\s+key|Select\s+account\s+to\s+log\s+in/i.test(text);

        if (!hasSetupUi && accounts.length === 0) {
            try {
                var nodes = document.querySelectorAll('h1, h2, h3, h4, p, span, button, div');
                for (var j = 0; j < nodes.length && j < 250; j++) {
                    var t = (nodes[j].textContent || '').trim();
                    if (t && t.length <= 64 && t.indexOf('\n') === -1 && nearRe.test(t)) {
                        var low = t.toLowerCase();
                        if (accounts.indexOf(low) === -1) accounts.push(low);
                    }
                }
            } catch (e) {}
        }

        var onHotHost = host === 'tgapp.herewallet.app' || host === 'my.herewallet.app' || host.slice(-15) === '.herewallet.app';
        var loggedIn = Boolean(onHotHost && !hasSetupUi && (hasEncrypted || accounts.length > 0));

        return JSON.stringify({
            loggedIn: loggedIn,
            accountId: accounts[0] || null,
            allAccounts: accounts,
            path: path
        });
    } catch (e) {
        return JSON.stringify({ loggedIn: false, accountId: null, allAccounts: [], path: '' });
    }
})();
    """.trimIndent()

    fun buildStepScript(
        secret: String?,
        accountId: String?,
        allowImport: Boolean,
        expectInitialized: Boolean = false,
        expectReady: Boolean = false,
    ): String {
        val secJson = if (secret != null) JSONObject.quote(secret) else "null"
        val idJson = if (accountId != null) JSONObject.quote(accountId) else "null"
        val importFlag = if (allowImport) "true" else "false"
        val expectInitFlag = if (expectInitialized) "true" else "false"
        val expectReadyFlag = if (expectReady) "true" else "false"

        return """
(function() {
    try {
        var host = String(location.hostname || '').toLowerCase();
        var allowedHost = host === 'tgapp.herewallet.app' || host === 'my.herewallet.app' || host.slice(-15) === '.herewallet.app';
        if (window !== window.top || !allowedHost) {
            return JSON.stringify({ state: 'blocked_origin', url: String(location.href || ''), detectedAccountId: null, screenText: '', detail: 'Untrusted origin' });
        }

        if (!document.getElementById('__ec_hot_css') && document.head) {
            var st = document.createElement('style');
            st.id = '__ec_hot_css';
            st.textContent = 'video { z-index: -9999 !important; pointer-events: none !important; }';
            document.head.appendChild(st);
        }

        var secret = $secJson;
        var targetId = $idJson;
        var allowImport = $importFlag;
        var expectInitialized = $expectInitFlag;
        var expectReady = $expectReadyFlag;

        function isVisible(el) {
            if (!el) return false;
            var s = window.getComputedStyle(el);
            if (!s || s.display === 'none' || s.visibility === 'hidden') return false;
            var r = el.getBoundingClientRect();
            return (r.width > 0 && r.height > 0) || el.offsetParent !== null;
        }

        function humanClick(el) {
            if (!el) return false;
            try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
            var rect = el.getBoundingClientRect();
            var cx = rect.left + rect.width / 2;
            var cy = rect.top + rect.height / 2;
            var opts = { bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy };
            try { el.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch (e) {}
            try { el.dispatchEvent(new MouseEvent('mousedown', opts)); } catch (e) {}
            try { el.dispatchEvent(new PointerEvent('pointerup', opts)); } catch (e) {}
            try { el.dispatchEvent(new MouseEvent('mouseup', opts)); } catch (e) {}
            try { el.click(); } catch (e) {}
            return true;
        }

        function setReactValue(el, value) {
            if (!el) return false;
            el.focus();
            var prevVal = el.value;
            var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
            var desc = Object.getOwnPropertyDescriptor(proto, 'value');
            if (desc && desc.set) {
                desc.set.call(el, value);
            } else {
                el.value = value;
            }
            if (el._valueTracker) {
                try { el._valueTracker.setValue(prevVal); } catch (e) {}
            }
            try {
                el.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: value }));
            } catch (e) {
                el.dispatchEvent(new Event('input', { bubbles: true }));
            }
            el.dispatchEvent(new Event('change', { bubbles: true }));
            el.dispatchEvent(new Event('blur', { bubbles: true }));
            return true;
        }

        function findTermsCheckbox() {
            var cb = document.querySelector('input[type="checkbox"]');
            if (cb && !cb.checked && isVisible(cb)) return cb;
            var btns = document.querySelectorAll('button, [role="button"]');
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                if (!isVisible(b) || b.disabled) continue;
                var txt = (b.innerText || b.textContent || '').trim();
                if (/I\s+have\s+read\s+and\s+agree/i.test(txt)) return b;
            }
            var nodes = document.querySelectorAll('label, div, span, p');
            for (var j = 0; j < nodes.length; j++) {
                var n = nodes[j];
                if (!isVisible(n)) continue;
                var nt = (n.innerText || n.textContent || '').trim();
                if (nt.length < 120 && /^I\s+have\s+read\s+and\s+agree/i.test(nt)) {
                    return (n.closest && n.closest('button, [role="button"], label')) || n.parentElement || n;
                }
            }
            return null;
        }

        function isInsideFirstClaimModal(el) {
            var cur = el;
            for (var d = 0; d < 6 && cur; d++) {
                var ct = (cur.innerText || cur.textContent || '');
                if (ct.length < 700 && (/\+0\.01\s+HOT/i.test(ct) || /Follow\s+"?HOT\s+Updates"?/i.test(ct))) {
                    return true;
                }
                cur = cur.parentElement;
            }
            return false;
        }

        function findButton(re, skipFirstClaim) {
            var btns = Array.prototype.slice.call(document.querySelectorAll('button, [role="button"], a'));
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                if (!isVisible(b) || b.disabled) continue;
                if (skipFirstClaim && isInsideFirstClaimModal(b)) continue;
                var txt = (b.innerText || b.textContent || '').trim();
                if (re.test(txt)) return b;
            }
            return null;
        }

        // Fallback for a claim button whose label carries more than the bare words, e.g. "Claim 1.25 HOT": it must
        // start with "Claim", name HOT as its own word, and stay as short as a button label.
        function findClaimButtonLoose(skipFirstClaim) {
            var btns = Array.prototype.slice.call(document.querySelectorAll('button, [role="button"], a'));
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                if (!isVisible(b) || b.disabled) continue;
                if (skipFirstClaim && isInsideFirstClaimModal(b)) continue;
                var txt = (b.innerText || b.textContent || '').trim();
                if (txt.length <= 48 && /^Claim\s/i.test(txt) && /\bHOT\b/i.test(txt)) return b;
            }
            return null;
        }

        function findTabControl(re) {
            var btn = findButton(re, false);
            if (btn) return btn;
            var nodes = document.querySelectorAll('div, span, p');
            for (var i = 0; i < nodes.length; i++) {
                var n = nodes[i];
                if (!isVisible(n)) continue;
                var txt = (n.innerText || n.textContent || '').trim();
                if (re.test(txt)) {
                    var parentBtn = n.closest ? n.closest('button, [role="button"]') : null;
                    if (parentBtn && !parentBtn.disabled) return parentBtn;
                    return n;
                }
            }
            return null;
        }

        function matchesNearTarget(rt, targetLow) {
            if (!targetLow || !rt) return false;
            var rtLow = rt.toLowerCase();
            if (rtLow.indexOf(targetLow) !== -1) return true;
            if (targetLow.length > 16) {
                var head = targetLow.slice(0, 8);
                var tail = targetLow.slice(-8);
                if (rtLow.indexOf(head) !== -1 && rtLow.indexOf(tail) !== -1) return true;
            }
            return false;
        }

        var url = String(location.href || '');
        var path = String(location.pathname || '');
        var text = (document.body && document.body.innerText) ? document.body.innerText : '';
        var onboardRe = /Create\s+(?:new\s+)?(?:wallet|account)|Import\s+(?:existing\s+)?account|Add\s+account|Welcome\s+to\s+HOT\s+Wallet|Import\s+with\s+HOT\s+Wallet\s+QR|Setup\s+wallet/i;
        var selectAccRe = /Select\s+account\s+to\s+log\s+in/i;

        function detectNearId() {
            var nearRe = /^(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64})$/i;
            var keyPrefixRe = /^(?:tg:\d+:)?([a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64}):/i;
            try {
                for (var i = 0; i < localStorage.length; i++) {
                    var k = String(localStorage.key(i) || '');
                    var m = k.match(keyPrefixRe);
                    if (m && m[1]) {
                        var found = m[1].toLowerCase();
                        if (targetId && found === targetId.toLowerCase()) return found;
                    }
                }
                for (var j = 0; j < localStorage.length; j++) {
                    var k2 = String(localStorage.key(j) || '');
                    var m2 = k2.match(keyPrefixRe);
                    if (m2 && m2[1]) return m2[1].toLowerCase();
                }
            } catch (e) {}
            if (path.indexOf('/auth') === 0 || selectAccRe.test(text) || onboardRe.test(text)) {
                return null;
            }
            try {
                var nodes = document.querySelectorAll('h1, h2, h3, h4, p, span, button');
                for (var n = 0; n < nodes.length && n < 200; n++) {
                    var t = (nodes[n].textContent || '').trim();
                    if (t && t.length <= 64 && t.indexOf('\n') === -1 && nearRe.test(t)) {
                        return t.toLowerCase();
                    }
                }
            } catch (e) {}
            return null;
        }

        function hasEncryptedWallet() {
            try {
                for (var i = 0; i < localStorage.length; i++) {
                    var k = String(localStorage.key(i) || '');
                    if (/^device:[^:]+:encrypted$/i.test(k) || k === 'encrypted') {
                        var v = localStorage.getItem(k);
                        if (v && v.length > 20 && v !== 'null') return true;
                    }
                }
            } catch (e) {}
            return false;
        }

        function hasHotCache() {
            try {
                for (var i = 0; i < localStorage.length; i++) {
                    var k = String(localStorage.key(i) || '');
                    if (k.indexOf(':hot:cache') !== -1) {
                        var v = localStorage.getItem(k);
                        if (v && v.length > 20 && v !== 'null') return true;
                    }
                }
            } catch (e) {}
            return false;
        }

        var encryptedPresent = hasEncryptedWallet();
        var detectedId = detectNearId();
        var signedIn = encryptedPresent || Boolean(detectedId);

        function out(state, detail) {
            return JSON.stringify({ state: state, url: url, detectedAccountId: detectedId, screenText: text, detail: detail || '' });
        }

        // 0. Cold-boot race guard: encrypted session exists while IndexedDB is still initializing accounts.account
        if (encryptedPresent && path.indexOf('/auth') !== 0 && !selectAccRe.test(text)) {
            if (!window.__hotBootStartAt) window.__hotBootStartAt = Date.now();
            if (onboardRe.test(text) && Date.now() - window.__hotBootStartAt < 28000) {
                return out('wallet_booting', 'Booting encrypted HOT session...');
            }
        }

        // 0b. Updated Terms & Privacy modal on existing sessions ("Accept & Continue")
        var acceptUpdatedTermsBtn = findButton(/Accept\s*&\s*Continue/i, false);
        if (acceptUpdatedTermsBtn && Date.now() - (window.__hotAcceptModalAt || 0) > 3000) {
            window.__hotAcceptModalAt = Date.now();
            humanClick(acceptUpdatedTermsBtn);
            return out('accepted_terms_modal', 'Accepted updated HOT terms');
        }

        // 1. NeedGas popup: pay claim fee in HOT
        var continueHotBtn = findButton(/Continue\s+with\s+HOT/i, false);
        if (continueHotBtn) {
            if (Date.now() - (window.__hotGasAt || 0) > 4500) {
                window.__hotGasAt = Date.now();
                humanClick(continueHotBtn);
                return out('clicked_continue_hot', 'Confirmed network fee in HOT');
            }
            return out('claiming_wait', 'Submitting claim with HOT fee...');
        }

        // 2. Account selector after seed/key parse (Select account to log in)
        if (selectAccRe.test(text)) {
            var targetLow = targetId ? targetId.toLowerCase() : '';
            var rows = document.querySelectorAll('button, [role="button"]');
            var matchedRow = null;
            for (var r = 0; r < rows.length; r++) {
                var el = rows[r];
                if (!isVisible(el) || el.disabled) continue;
                var rt = (el.innerText || el.textContent || '').trim();
                if (!rt || rt.length > 160) continue;
                if (/^\s*(?:Non-MPC|MPC|Continue|Back|Cancel)\s*$/i.test(rt)) continue;
                if (targetLow && matchesNearTarget(rt, targetLow)) {
                    matchedRow = el;
                    break;
                }
            }

            if (targetLow && !matchedRow) {
                if (!window.__hotTriedNonMpc) {
                    window.__hotTriedNonMpc = true;
                    window.__hotSwitchAt = Date.now();
                    var nonMpcBtn = findTabControl(/^\s*Non-MPC\s*$/i);
                    if (nonMpcBtn) {
                        humanClick(nonMpcBtn);
                        return out('switching_mpc_tab', 'Checking Non-MPC accounts...');
                    }
                } else if (!window.__hotTriedMpc && Date.now() - (window.__hotSwitchAt || 0) > 1600) {
                    window.__hotTriedMpc = true;
                    window.__hotSwitchAt = Date.now();
                    var mpcBtn = findTabControl(/^\s*MPC\s*$/i);
                    if (mpcBtn) {
                        humanClick(mpcBtn);
                        return out('switching_mpc_tab', 'Checking MPC accounts...');
                    }
                } else if (window.__hotTriedNonMpc && window.__hotTriedMpc && Date.now() - (window.__hotSwitchAt || 0) > 2200) {
                    return out('import_wrong_account', 'Key belongs to another NEAR account, not ' + targetId);
                }
                return out('pick_account_wait', 'Checking derived HOT accounts...');
            }

            if (matchedRow && (!window.__hotPickedAcc || Date.now() - (window.__hotPickedAt || 0) > 8000)) {
                window.__hotPickedAcc = true;
                window.__hotPickedAt = Date.now();
                humanClick(matchedRow);
                return out('account_picked', 'Selected HOT account');
            }

            var selContinue = findButton(/^\s*Continue\s*$/i, false);
            if (selContinue && Date.now() - (window.__hotFinishAt || 0) > 4000) {
                window.__hotFinishAt = Date.now();
                humanClick(selContinue);
                return out('import_finishing', 'Finishing HOT import...');
            }
            return out('pick_account_wait', 'Confirming HOT account...');
        }

        // 3. Seed phrase / private key entry (/auth/import/key)
        if (path.indexOf('/auth/import/key') === 0 || /Seed\s+or\s+private\s+key/i.test(text)) {
            if (!allowImport || !secret) return out('needs_setup', 'HOT session not signed in');
            var ta = document.querySelector('textarea');
            if (ta && isVisible(ta)) {
                if ((ta.value || '').trim() !== secret.trim()) {
                    setReactValue(ta, secret.trim());
                    return out('secret_filled', 'Entered HOT credential');
                }
                if (window.__hotFindAt && Date.now() - window.__hotFindAt > 1800 &&
                    /is\s+invalid|No\s+accounts\s+found|Incorrect|Invalid\s+private\s+key/i.test(text)) {
                    return out('import_failed', 'HOT Wallet could not import this key or seed phrase');
                }
                var contBtn = findButton(/^\s*Continue\s*$/i, false);
                if (!contBtn) {
                    var termsBtn = findTermsCheckbox();
                    if (termsBtn && Date.now() - (window.__hotTermsAt || 0) > 2500) {
                        window.__hotTermsAt = Date.now();
                        try { termsBtn.click(); } catch (e) { humanClick(termsBtn); }
                        return out('terms_accepted', 'Accepted HOT Terms of Use');
                    }
                    if (window.__hotTermsAt && Date.now() - window.__hotTermsAt > 1600 && Date.now() - (window.__hotRefillAt || 0) > 3500) {
                        window.__hotRefillAt = Date.now();
                        setReactValue(ta, secret.trim());
                    }
                }
                if (contBtn && Date.now() - (window.__hotFindAt || 0) > 7000) {
                    window.__hotFindAt = Date.now();
                    window.__hotTriedNonMpc = false;
                    window.__hotTriedMpc = false;
                    window.__hotPickedAcc = false;
                    humanClick(contBtn);
                    return out('find_clicked', 'Submitting HOT credential...');
                }
                return out('secret_wait', 'Waiting for HOT import validation...');
            }
            if (/Importing\s+an\s+account/i.test(text)) {
                return out('import_loading', 'Importing HOT account...');
            }
            return out('import_loading', 'Loading HOT import form...');
        }

        // 4. Auth/onboarding screens
        if (path.indexOf('/auth') === 0 || (!signedIn && onboardRe.test(text))) {
            if (!allowImport) return out('needs_setup', 'HOT wallet session not signed in');
            var seedOpt = findButton(/Seed\s+phrase\s+or\s+private\s+key|Import\s+(?:existing\s+)?account|Add\s+account|Log\s*in/i, false);
            if (seedOpt && Date.now() - (window.__hotAuthClickAt || 0) > 3500) {
                window.__hotAuthClickAt = Date.now();
                humanClick(seedOpt);
                return out('clicked_import_existing', 'Opening HOT key import...');
            }
            return out('needs_setup', 'On HOT onboarding screen');
        }

        // 5. Signed-in home -> open Storage / /hot via SPA click or postMessage (no hard reload)
        if (signedIn && path.indexOf('/hot') !== 0) {
            if (!window.__hotHomeEnteredAt) window.__hotHomeEnteredAt = Date.now();
            window.__hotScreenEnteredAt = 0;
            var storageHeads = document.querySelectorAll('h4, h3, p, span, button, [role="button"], div');
            for (var s = 0; s < storageHeads.length; s++) {
                var stTxt = (storageHeads[s].textContent || '').trim();
                if (/^Storage$/i.test(stTxt) && isVisible(storageHeads[s])) {
                    if (Date.now() - (window.__hotStorageClickAt || 0) > 4000) {
                        window.__hotStorageClickAt = Date.now();
                        var cardTarget = (storageHeads[s].closest && storageHeads[s].closest('button, [role="button"], div')) || storageHeads[s];
                        humanClick(cardTarget);
                    }
                    return out('on_wallet_home', 'Opening HOT Storage...');
                }
            }
            if (hasHotCache() || Date.now() - window.__hotHomeEnteredAt > 3200) {
                if (Date.now() - (window.__hotPostNavAt || 0) > 3500) {
                    window.__hotPostNavAt = Date.now();
                    try { window.postMessage({ navigate: '/hot' }, window.location.origin); } catch (e) {}
                }
            }
            return out('on_wallet_home', 'Opening HOT Storage...');
        }

        // 6. On /hot Storage screen
        window.__hotHomeEnteredAt = 0;
        if (!window.__hotScreenEnteredAt) window.__hotScreenEnteredAt = Date.now();

        // 6a. Dismiss first-visit HOT tutorial overlay ("Click anywhere to continue")
        if (/Click\s+anywhere\s+to\s+continue/i.test(text)) {
            if (Date.now() - (window.__hotTutClickAt || 0) > 1200) {
                window.__hotTutClickAt = Date.now();
                var tutNodes = document.querySelectorAll('div, p, span');
                for (var ti = 0; ti < tutNodes.length; ti++) {
                    var tt = (tutNodes[ti].textContent || '').trim();
                    if (/Click\s+anywhere\s+to\s+continue/i.test(tt) && isVisible(tutNodes[ti])) {
                        humanClick(tutNodes[ti].parentElement || tutNodes[ti]);
                        break;
                    }
                }
            }
            return out('wallet_loading_hot', 'Dismissing HOT tutorial overlay...');
        }

        // 6b. Dismiss stray FirstClaimHOT sheet on already-initialized accounts by bouncing through /
        if (expectInitialized && /Follow\s+"?HOT\s+Updates"?|\+0\.01\s+HOT/i.test(text) && Date.now() - window.__hotScreenEnteredAt < 25000) {
            if (Date.now() - (window.__hotDismissRegAt || 0) > 3500) {
                window.__hotDismissRegAt = Date.now();
                try { window.postMessage({ navigate: '/' }, window.location.origin); } catch (e) {}
            }
            return out('wallet_loading_hot', 'Syncing existing HOT account state...');
        }

        if (/\bClaiming\s+in\s+queue|\bClaiming\s*(?:\u2026|\.\.\.)|^\s*Claiming\s*$/im.test(text)) {
            return out('claiming_wait', 'HOT is still processing a claim...');
        }

        var newsBtn = findButton(/Check\s+NEWS/i, false);
        if (newsBtn) {
            if (Date.now() - (window.__hotNewsAt || 0) > 4000) {
                window.__hotNewsAt = Date.now();
                humanClick(newsBtn);
                return out('checked_news', 'Checked HOT NEWS requirement');
            }
            return out('checked_news', 'Clearing HOT NEWS gate...');
        }

        var claimBtn = findButton(/^\s*Claim\s+HOT\s*$/i, expectInitialized);
        if (!claimBtn) claimBtn = findClaimButtonLoose(expectInitialized);
        if (claimBtn) {
            var hasFilled = /\bFilled\b/.test(text);
            var hasToFill = /\d+\s*[hm]\s+to\s+fill/i.test(text);
            if (hasFilled || !hasToFill) {
                return out('claim_ready', 'Claim HOT ready');
            }
            return out('claim_ready_partial', 'Claim HOT available (storage filling)');
        }

        if (/In\s+storage|HOT\s+Balance|\bto\s+fill\b/i.test(text)) {
            var isZeroHydrating = /HOT\s+Balance\s*:\s*0(?:\.0+)?\b/i.test(text) && /In\s+storage\s*:\s*0(?:\.0+)?\b/i.test(text);
            var waitingForReady = expectReady && !/\bFilled\b/.test(text);
            if ((waitingForReady || isZeroHydrating) && Date.now() - window.__hotScreenEnteredAt < 22000) {
                return out('wallet_loading_hot', 'Syncing HOT Storage balance...');
            }
            return out('claim_cooling', 'HOT Storage loaded (filling)');
        }

        if (signedIn) {
            return out('wallet_loading_hot', 'Loading HOT Storage...');
        }

        return out('loading', 'Waiting for HOT Wallet SPA');
    } catch (err) {
        return JSON.stringify({ state: 'js_error', url: String(location.href || ''), detectedAccountId: null, screenText: '', detail: String(err && err.message ? err.message : err) });
    }
})();
        """.trimIndent()
    }

    fun buildClickClaimScript(): String = """
(function() {
    var host = String(location.hostname || '').toLowerCase();
    if (host !== 'tgapp.herewallet.app' && host !== 'my.herewallet.app' && host.slice(-15) !== '.herewallet.app') {
        return JSON.stringify({ clicked: false });
    }
    function isInsideFirstClaimModal(el) {
        var cur = el;
        for (var d = 0; d < 6 && cur; d++) {
            var ct = (cur.innerText || cur.textContent || '');
            if (ct.length < 700 && (/\+0\.01\s+HOT/i.test(ct) || /Follow\s+"?HOT\s+Updates"?/i.test(ct))) {
                return true;
            }
            cur = cur.parentElement;
        }
        return false;
    }
    var btns = Array.prototype.slice.call(document.querySelectorAll('button, [role="button"]'));
    var targets = [/Continue\s+with\s+HOT/i, /^\s*Claim\s+HOT\s*$/i];
    for (var t = 0; t < targets.length; t++) {
        for (var i = 0; i < btns.length; i++) {
            var b = btns[i];
            if (t === 1 && isInsideFirstClaimModal(b)) continue;
            var txt = (b.innerText || b.textContent || '').trim();
            var s = window.getComputedStyle(b);
            if (targets[t].test(txt) && !b.disabled && s && s.display !== 'none' && s.visibility !== 'hidden') {
                var rect = b.getBoundingClientRect();
                var opts = { bubbles: true, cancelable: true, view: window, clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2 };
                try { b.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch (e) {}
                try { b.dispatchEvent(new MouseEvent('mousedown', opts)); } catch (e) {}
                try { b.dispatchEvent(new PointerEvent('pointerup', opts)); } catch (e) {}
                try { b.dispatchEvent(new MouseEvent('mouseup', opts)); } catch (e) {}
                b.click();
                return JSON.stringify({ clicked: true, label: txt });
            }
        }
    }
    // Fallback: the same claim button with a longer label, e.g. "Claim 1.25 HOT" (see the step script).
    for (var j = 0; j < btns.length; j++) {
        var fb = btns[j];
        if (isInsideFirstClaimModal(fb)) continue;
        var ftxt = (fb.innerText || fb.textContent || '').trim();
        if (ftxt.length > 48 || !/^Claim\s/i.test(ftxt) || !/\bHOT\b/i.test(ftxt)) continue;
        var fs = window.getComputedStyle(fb);
        if (fb.disabled || !fs || fs.display === 'none' || fs.visibility === 'hidden') continue;
        var frect = fb.getBoundingClientRect();
        var fopts = { bubbles: true, cancelable: true, view: window, clientX: frect.left + frect.width / 2, clientY: frect.top + frect.height / 2 };
        try { fb.dispatchEvent(new PointerEvent('pointerdown', fopts)); } catch (e) {}
        try { fb.dispatchEvent(new MouseEvent('mousedown', fopts)); } catch (e) {}
        try { fb.dispatchEvent(new PointerEvent('pointerup', fopts)); } catch (e) {}
        try { fb.dispatchEvent(new MouseEvent('mouseup', fopts)); } catch (e) {}
        fb.click();
        return JSON.stringify({ clicked: true, label: ftxt });
    }
    return JSON.stringify({ clicked: false });
})();
    """.trimIndent()
}
