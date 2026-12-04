package app.meteorclaimer.moon.engine

import org.json.JSONObject

object MeteorAutomationJs {
    /**
     * Strictly verifies whether Vault Browser is genuinely signed in to Meteor Wallet
     * on a wallet route (excluding add_wallet setup/password pages) with a valid NEAR ID.
     *
     * Meteor shows its sign-in form on every route while the saved vault is locked, and keeps the account names in
     * localStorage meanwhile. So the account names alone don't mean that anyone is signed in: see `locked`.
     */
    fun buildVerifySessionScript(): String = """
(function() {
    try {
        var host = String(location.hostname || '').toLowerCase();
        var path = String(location.pathname || '');
        var text = (document.body && document.body.innerText) ? document.body.innerText : '';
        var nearRe = /^(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64})$/i;

        function cleanId(v) {
            if (!v || typeof v !== 'string') return null;
            var c = v.replace(/["']/g, '').trim().toLowerCase();
            return nearRe.test(c) ? c : null;
        }

        var selected = cleanId(localStorage.getItem('selectedAccountId'));
        var accounts = [];
        try {
            var parsed = JSON.parse(localStorage.getItem('allAccounts') || '[]');
            if (Array.isArray(parsed)) {
                for (var i = 0; i < parsed.length; i++) {
                    var item = parsed[i];
                    var candidate = typeof item === 'string'
                        ? cleanId(item)
                        : cleanId(item && (item.accountId || item.account_id || item.id));
                    if (candidate && accounts.indexOf(candidate) === -1) {
                        accounts.push(candidate);
                    }
                }
            }
        } catch (e) {}

        // Meteor can also keep a vault without a password. It opens such a vault by itself.
        var noPassword = false;
        try {
            noPassword = (JSON.parse(localStorage.getItem('walletEncryption') || '{}') || {}).type === 'insecure_key';
        } catch (e) {}

        var hasSetupUi = /Create a Password|Import an existing wallet|How would you like to import|The Choice is Yours/i.test(text);
        var onWalletRoute = host === 'wallet.meteorwallet.app' && path.indexOf('/wallet') === 0;
        var hasValidAccount = Boolean(selected || accounts.length > 0);

        var pwInput = document.querySelector('input[placeholder="Enter Password"], input[type="password"]');
        var hasUnlockBtn = Array.prototype.some.call(document.querySelectorAll('button'), function(b) {
            return /^\s*Unlock\s*$/i.test(b.textContent || '');
        });
        var locked = Boolean(host === 'wallet.meteorwallet.app' && pwInput && pwInput.getClientRects().length > 0 &&
            !document.querySelector('input[placeholder="Confirm Password"]') &&
            (hasUnlockBtn || /Forgot password/i.test(text)));
        // Before Meteor has drawn anything there is no form to see yet either.
        var drawn = text.replace(/\s+/g, ' ').trim().length > 40;
        var loggedIn = Boolean(onWalletRoute && !hasSetupUi && hasValidAccount && drawn && !locked);

        return JSON.stringify({
            loggedIn: loggedIn,
            locked: locked,
            noPassword: noPassword,
            accountId: selected || (accounts[0] || null),
            allAccounts: accounts,
            path: path
        });
    } catch (e) {
        return JSON.stringify({ loggedIn: false, locked: false, noPassword: false, accountId: null, allAccounts: [], path: '' });
    }
})();
    """.trimIndent()

    /**
     * Opens Meteor's lock screen in the Vault Browser with the vault password that Eclipse made up when it imported a key.
     * The user has never seen that password, so without this they'd be stuck on a screen they can't get past.
     *
     * Like the claim's step script, it taps Unlock at most every 3.5 s (10 s after a refusal) and gives up after two
     * refusals. On top of that, it leaves alone whatever someone typed into the field, never touches Meteor's
     * create-password form, and taps only while [allowClick] is set, so that the app can stop it after a few tries.
     *
     * States: blocked_origin, not_locked, user_typing, unlocking, unlock_clicked, click_limit, unlock_rejected, js_error.
     */
    fun buildUnlockScript(password: String, allowClick: Boolean): String {
        val pwJson = JSONObject.quote(password)
        val clickFlag = if (allowClick) "true" else "false"
        return """
(function() {
    'use strict';
    // Any other page must learn nothing, not even through a function of its own that this script calls: a page can
    // redefine String or JSON, but not window, top, location or the comparison. Strict mode also keeps this function
    // out of reach through .caller.
    if (window !== window.top || location.origin !== 'https://wallet.meteorwallet.app') {
        return '{"state":"blocked_origin"}';
    }
    try {
        var password = $pwJson;
        var allowClick = $clickFlag;
        function out(state) { return JSON.stringify({ state: state }); }

        function isVisible(el) {
            if (!el) return false;
            var s = window.getComputedStyle(el);
            if (!s || s.display === 'none' || s.visibility === 'hidden') return false;
            var r = el.getBoundingClientRect();
            return (r.width > 0 && r.height > 0) || el.offsetParent !== null;
        }

        function humanClick(el) {
            try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
            var rect = el.getBoundingClientRect();
            var opts = { bubbles: true, cancelable: true, view: window, clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2 };
            try { el.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch (e) {}
            try { el.dispatchEvent(new MouseEvent('mousedown', opts)); } catch (e) {}
            try { el.dispatchEvent(new PointerEvent('pointerup', opts)); } catch (e) {}
            try { el.dispatchEvent(new MouseEvent('mouseup', opts)); } catch (e) {}
            try { el.click(); } catch (e) {}
        }

        function setReactValue(el, value) {
            el.focus();
            var desc = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
            if (desc && desc.set) desc.set.call(el, value); else el.value = value;
            try {
                el.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: value }));
            } catch (e) {
                el.dispatchEvent(new Event('input', { bubbles: true }));
            }
            el.dispatchEvent(new Event('change', { bubbles: true }));
            el.dispatchEvent(new Event('blur', { bubbles: true }));
        }

        function findButton(re) {
            var btns = document.querySelectorAll('button, a[role="button"], [role="button"]');
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                if (!isVisible(b) || b.disabled) continue;
                if (re.test((b.innerText || b.textContent || '').trim())) return b;
            }
            return null;
        }

        var text = (document.body && document.body.innerText) ? document.body.innerText : '';
        // A lock screen has one password field. The create-password form has two, and Eclipse never makes a vault here.
        if (document.querySelector('input[placeholder="Confirm Password"]') ||
            document.querySelectorAll('input[type="password"]').length > 1) return out('not_locked');
        var pwdInput = document.querySelector('input[placeholder="Enter Password"]') || document.querySelector('input[type="password"]');
        // The button can't be found while Meteor is busy checking a password, so the link counts too.
        var unlockBtn = findButton(/^\s*Unlock\s*$/i);
        if (!pwdInput || !isVisible(pwdInput) || !(unlockBtn || /Forgot password/i.test(text))) return out('not_locked');

        // Whatever someone typed stays. Eclipse waits until the field is empty again.
        var value = pwdInput.value || '';
        if (value !== '' && value !== password) return out('user_typing');

        var sinceUnlock = Date.now() - (window.__ecUnlockAt || 0);
        // Meteor's own words for a wrong password, as in the step script. Other problems have other words.
        var refused = /Password was incorrect|(?:incorrect|wrong|invalid)\s+password/i.test(text);
        if (window.__ecUnlockAt && refused && !window.__ecRefusalCounted && sinceUnlock > 800) {
            window.__ecRefusalCounted = true;
            window.__ecRefusals = (window.__ecRefusals || 0) + 1;
        }
        if (window.__ecRefusals >= 2) return out('unlock_rejected');

        if (value !== password) setReactValue(pwdInput, password);
        // The message stays up for about 8 s. Wait it out, so that one refusal is never counted as two.
        if (unlockBtn && sinceUnlock > (refused ? 10000 : 3500)) {
            if (!allowClick) return out('click_limit');
            window.__ecUnlockAt = Date.now();
            window.__ecRefusalCounted = false;
            humanClick(unlockBtn);
            return out('unlock_clicked');
        }
        return out('unlocking');
    } catch (e) {
        return '{"state":"js_error"}';
    }
})();
        """.trimIndent()
    }

    /**
     * Generates a single atomic inspection + navigation/import step script.
     * Enforces top-frame strict origin check before touching credentials.
     * Does NOT click the final Harvest button on its own — returns state='harvest_ready' so
     * Kotlin applies an organic human reading pause before calling buildClickHarvestScript().
     */
    fun buildStepScript(
        password: String?,
        secret: String?,
        accountId: String?,
        isSeedPhrase: Boolean,
        allowImport: Boolean,
    ): String {
        val pwJson = if (password != null) JSONObject.quote(password) else "null"
        val secJson = if (secret != null) JSONObject.quote(secret) else "null"
        val idJson = if (accountId != null) JSONObject.quote(accountId) else "null"
        val methodLabel = JSONObject.quote(if (isSeedPhrase) "Secret Phrase" else "Private Key")
        val importFlag = if (allowImport) "true" else "false"

        return """
(function() {
    try {
        if (window !== window.top || String(location.origin || '').toLowerCase() !== 'https://wallet.meteorwallet.app') {
            return JSON.stringify({ state: 'blocked_origin', url: String(location.href || ''), detectedAccountId: null, screenText: '', detail: 'Untrusted origin' });
        }

        var password = $pwJson;
        var secret = $secJson;
        var targetId = $idJson;
        var methodLabel = $methodLabel;
        var allowImport = $importFlag;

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
            var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
            var desc = Object.getOwnPropertyDescriptor(proto, 'value');
            if (desc && desc.set) {
                desc.set.call(el, value);
            } else {
                el.value = value;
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

        function findButton(re, excludeTabs) {
            var btns = Array.prototype.slice.call(document.querySelectorAll('button, a[role="button"], [role="button"]'));
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                if (!isVisible(b) || b.disabled) continue;
                if (excludeTabs && (b.getAttribute('role') === 'tab' || (b.className && String(b.className).indexOf('chakra-tabs__tab') !== -1))) continue;
                var txt = (b.innerText || b.textContent || '').trim();
                if (re.test(txt)) return b;
            }
            return null;
        }

        function detectNearId() {
            try {
                var nearRe = /^(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64})$/i;
                var sel = localStorage.getItem('selectedAccountId');
                if (sel) {
                    var c = sel.replace(/["']/g, '').trim().toLowerCase();
                    if (nearRe.test(c)) return c;
                }
                var arr = JSON.parse(localStorage.getItem('allAccounts') || '[]');
                if (Array.isArray(arr)) {
                    for (var i = 0; i < arr.length; i++) {
                        var item = arr[i];
                        var rawId = typeof item === 'string' ? item : (item && (item.accountId || item.account_id || item.id));
                        if (rawId && typeof rawId === 'string') {
                            var norm = rawId.replace(/["']/g, '').trim().toLowerCase();
                            if (nearRe.test(norm)) return norm;
                        }
                    }
                }
                var hdr = document.querySelector('header') || document.body;
                if (hdr) {
                    var els = hdr.querySelectorAll('p, span, div, button');
                    for (var h = 0; h < els.length; h++) {
                        var hTxt = (els[h].textContent || '').trim();
                        if (hTxt && hTxt.length <= 70 && hTxt.indexOf('\n') === -1 && hTxt.indexOf('...') === -1) {
                            var hNorm = hTxt.toLowerCase();
                            if (nearRe.test(hNorm)) return hNorm;
                        }
                    }
                }
            } catch (e) {}
            return null;
        }

        var url = String(location.href || '');
        var text = (document.body && document.body.innerText) ? document.body.innerText : '';
        var detectedId = detectNearId();
        function out(state, detail) {
            return JSON.stringify({ state: state, url: url, detectedAccountId: detectedId, screenText: text, detail: detail || '' });
        }

        if (/Sorry,\s+you\s+have\s+been\s+blocked|Attention\s+Required!\s*\|\s*Cloudflare/i.test(text)) {
            return out('blocked_waf', 'Cloudflare WAF blocked request');
        }

        // 1. Check post-harvest modals
        var revealBtn = findButton(/Click to reveal prize/i, false);
        if (revealBtn) {
            humanClick(revealBtn);
            return out('modal_reveal', 'Clicked reveal prize');
        }
        var contModalBtn = findButton(/Click to continue/i, false);
        if (contModalBtn) {
            humanClick(contModalBtn);
            return out('modal_continue', 'Clicked continue');
        }
        if (/Share on X/i.test(text)) {
            var closeModalBtn = findButton(/^\s*Close\s*$/i, false);
            if (closeModalBtn) {
                humanClick(closeModalBtn);
                return out('modal_close', 'Closed harvest summary');
            }
        }

        // 2. Check create password step (during import)
        var confirmInput = document.querySelector('input[placeholder="Confirm Password"]');
        var pwdInput = document.querySelector('input[placeholder="Enter Password"]');
        if (confirmInput && isVisible(confirmInput) && pwdInput) {
            // Only an import may create a vault: an empty one would hide that the wallet's sign-in is gone.
            if (!allowImport) return out('needs_setup', 'Wallet session not logged in');
            if (!password) return out('needs_password', 'Missing password for wallet vault');
            if ((pwdInput.value || '') !== password) setReactValue(pwdInput, password);
            if ((confirmInput.value || '') !== password) setReactValue(confirmInput, password);
            var cb = document.querySelector('input[type="checkbox"]');
            if (cb && !cb.checked) {
                var ctrl = document.querySelector('.chakra-checkbox__control');
                var lbl = cb.closest ? cb.closest('label') : null;
                if (ctrl && isVisible(ctrl)) humanClick(ctrl);
                else if (lbl && isVisible(lbl)) humanClick(lbl);
                else humanClick(cb);
            }
            var submitBtn = document.querySelector('button[type="submit"]') || findButton(/^\s*Continue\s*$/i, false);
            if (submitBtn && isVisible(submitBtn) && !submitBtn.disabled) {
                if (Date.now() - (window.__mcPwAt || 0) > 3500) {
                    window.__mcPwAt = Date.now();
                    humanClick(submitBtn);
                    return out('password_submitted', 'Created local vault password');
                }
                return out('password_filled', 'Submitting local vault password...');
            }
            return out('password_filled', 'Waiting for Continue button to enable');
        }

        // 3. Check unlock screen. Its button can't be found while Meteor is busy checking a password, so the link counts too.
        var unlockBtn = findButton(/^\s*Unlock\s*$/i, false);
        if (pwdInput && isVisible(pwdInput) && (unlockBtn || /Forgot password/i.test(text))) {
            if (!password) return out('unlock_needed_no_password', 'Wallet is locked');
            var sinceUnlock = Date.now() - (window.__mcUnlockAt || 0);
            // Meteor's own words for a wrong password. Every other problem has another heading, such as "Something went wrong".
            var refused = /Password was incorrect|(?:incorrect|wrong|invalid)\s+password/i.test(text);
            if (window.__mcUnlockAt && refused && !window.__mcRefusalCounted && sinceUnlock > 800) {
                window.__mcRefusalCounted = true;
                window.__mcRefusals = (window.__mcRefusals || 0) + 1;
            }
            if (window.__mcRefusals >= 2) return out('unlock_rejected', 'Meteor rejected the vault password twice');
            if ((pwdInput.value || '') !== password) setReactValue(pwdInput, password);
            // The message stays up for about 8 s. Wait it out, so that one refusal is never counted as two.
            if (unlockBtn && sinceUnlock > (refused ? 10000 : 3500)) {
                window.__mcUnlockAt = Date.now();
                window.__mcRefusalCounted = false;
                humanClick(unlockBtn);
                return out('unlock_submitted', 'Submitted unlock password');
            }
            return out('unlock_submitted', 'Unlocking Meteor vault...');
        }

        // 4. Redirect to import if on create_new
        if (url.indexOf('/add_wallet/create_new') !== -1 || /Import an existing wallet/i.test(text)) {
            if (!allowImport) return out('needs_setup', 'Wallet session not logged in');
            var nodes = document.querySelectorAll('a, button, div, p, span');
            for (var j = 0; j < nodes.length; j++) {
                var t = (nodes[j].textContent || '').trim();
                if (/^Import an existing wallet$/i.test(t) && isVisible(nodes[j])) {
                    if (Date.now() - (window.__mcImpLinkAt || 0) > 3500) {
                        window.__mcImpLinkAt = Date.now();
                        humanClick(nodes[j]);
                    }
                    return out('clicked_import_existing', 'Opening import flow');
                }
            }
            return out('needs_setup', 'At create_new page');
        }

        // 6. Pick found account card & finish import after Find my account
        var accountBtns = [];
        var finishBtn = findButton(/^\s*(?:Import Selected Accounts|Import Accounts?|Back to Home|Go to Wallet|Continue|Done)\s*$/i, false);
        var accCheckBtns = document.querySelectorAll('button, [role="button"]');
        var accIdMatchRe = /(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64})/i;
        for (var m = 0; m < accCheckBtns.length; m++) {
            var ab = accCheckBtns[m];
            if (!isVisible(ab) || ab.disabled) continue;
            var bt = (ab.innerText || ab.textContent || '').trim();
            if (/^\s*(?:Import Selected Accounts|Import Accounts?|Back to Home|Go to Wallet|Continue|Done|Cancel)\s*$/i.test(bt)) continue;
            if (accIdMatchRe.test(bt)) accountBtns.push(ab);
        }
        var onPickScreen = /Import Your Account|Pick the wallet|Select account|Choose account|accounts?\s+found/i.test(text) ||
            (url.indexOf('/add_wallet/import_wallet') !== -1 && window.__mcFindAt && accountBtns.length > 0);
        if (onPickScreen) {
            var accBtn = null;
            for (var ma = 0; ma < accountBtns.length; ma++) {
                var abt = (accountBtns[ma].innerText || accountBtns[ma].textContent || '').trim();
                if (targetId && abt.toLowerCase().indexOf(targetId.toLowerCase()) !== -1) {
                    accBtn = accountBtns[ma];
                    break;
                }
                if (!targetId && !accBtn) accBtn = accountBtns[ma];
            }
            if (targetId && accountBtns.length > 0 && !accBtn) {
                return out('import_wrong_account', 'Key belongs to another NEAR account, not ' + targetId);
            }
            if (accBtn && (!window.__mcPickedAcc || Date.now() - (window.__mcPickedAccAt || 0) > 8000)) {
                window.__mcPickedAcc = true;
                window.__mcPickedAccAt = Date.now();
                humanClick(accBtn);
                return out('account_picked', 'Selected imported account');
            }
            if (finishBtn && Date.now() - (window.__mcFinishAt || 0) > 3500) {
                window.__mcFinishAt = Date.now();
                humanClick(finishBtn);
                return out('import_finishing', 'Finishing import');
            }
            return out('pick_account_wait', 'Confirming account import...');
        }

        // 7. Fill secret key / seed phrase screen & Find my account
        var findAccBtn = null;
        var rawBtns = document.querySelectorAll('button');
        for (var q = 0; q < rawBtns.length; q++) {
            var fbt = (rawBtns[q].innerText || rawBtns[q].textContent || '').trim();
            if (/Find my account|Import Wallet/i.test(fbt) && isVisible(rawBtns[q])) {
                findAccBtn = rawBtns[q];
                break;
            }
        }
        if (findAccBtn) {
            if (!allowImport || !secret) return out('needs_setup', 'Missing secret for import');
            var tas = document.querySelectorAll('textarea');
            var targetTa = null;
            for (var r = 0; r < tas.length; r++) {
                if (!tas[r].disabled && isVisible(tas[r])) {
                    targetTa = tas[r];
                    break;
                }
            }
            if (!targetTa) {
                var inps = document.querySelectorAll('input[type="text"], input[type="password"], input:not([type])');
                for (var ri = 0; ri < inps.length; ri++) {
                    if (!inps[ri].disabled && inps[ri].type !== 'checkbox' && isVisible(inps[ri])) {
                        targetTa = inps[ri];
                        break;
                    }
                }
            }
            if (targetTa) {
                if ((targetTa.value || '').trim() !== secret.trim()) {
                    setReactValue(targetTa, secret.trim());
                    return out('secret_filled', 'Entered credential into form');
                }
                if (window.__mcFindAt && Date.now() - window.__mcFindAt > 1500 &&
                    /No accounts?\s+found|Couldn'?t find|Could not find|Invalid|incorrect|failed to import/i.test(text)) {
                    return out('import_failed', 'Meteor could not find ' + (targetId || 'an account') + ' for this key/phrase');
                }
                if (!findAccBtn.disabled && Date.now() - (window.__mcFindAt || 0) > 7000) {
                    window.__mcFindAt = Date.now();
                    window.__mcPickedAcc = false;
                    humanClick(findAccBtn);
                    return out('find_clicked', 'Clicked Find my account');
                }
            }
            return out('secret_wait', 'Searching NEAR accounts...');
        }

        // 5. Choose import method screen (works regardless of heading text)
        if (allowImport && url.indexOf('/add_wallet') !== -1) {
            var allNodes = document.querySelectorAll('p, span, h1, h2, h3, h4, button, div');
            var matchedNode = null;
            for (var k = 0; k < allNodes.length; k++) {
                var mt = (allNodes[k].textContent || '').trim();
                if (mt === methodLabel && isVisible(allNodes[k])) {
                    matchedNode = allNodes[k];
                }
            }
            if (matchedNode) {
                if (window.__mcMethodClicked !== methodLabel || Date.now() - (window.__mcMethodAt || 0) > 4500) {
                    var clickTarget = (matchedNode.closest && matchedNode.closest('button, [role="button"], [tabindex]')) || matchedNode;
                    window.__mcMethodClicked = methodLabel;
                    window.__mcMethodAt = Date.now();
                    humanClick(clickTarget);
                }
                var step2Cont = findButton(/^\s*Continue\s*$/i, false);
                if (step2Cont && Date.now() - (window.__mcMethodContAt || 0) > 3500) {
                    window.__mcMethodContAt = Date.now();
                    humanClick(step2Cont);
                    return out('method_chosen', 'Selected ' + methodLabel);
                }
                return out('method_selecting', 'Selecting ' + methodLabel);
            }
        }

        if (url.indexOf('/add_wallet/import_wallet') !== -1 && allowImport) {
            return out('import_loading', 'Loading Meteor import step...');
        }

        if (url.indexOf('/add_wallet') !== -1) {
            return out('needs_setup', 'On /add_wallet');
        }

        // 8. Check wallet home -> need harvest_moon route
        if (url.indexOf('/harvest_moon') === -1 && url.indexOf('/wallet') !== -1) {
            var moonTab = findButton(/^\s*\$?MOON\s*$/i, false);
            if (moonTab && Date.now() - (window.__mcMoonTabAt || 0) > 3500) {
                window.__mcMoonTabAt = Date.now();
                humanClick(moonTab);
            }
            return out('on_wallet_home', 'Navigating to Harvest Moon tab');
        }

        // 9. Harvest Moon screen states
        if (/HARVESTING\.\./i.test(text)) {
            return out('harvesting_wait', 'Transaction submitting');
        }

        var harvestBtn = findButton(/^\s*Harvest\s*$/i, true);
        if (harvestBtn) {
            return out('harvest_ready', 'Harvest button ready');
        }

        if (/My\s+\$?MOON\s+Balance/i.test(text) || /Next\s+Harvest\s*:/i.test(text)) {
            return out('harvest_cooling', 'Vault screen loaded (cooling down or reading)');
        }

        if (/Initialize|Start\s+Harvesting|Start\s+Mining|Claim\s+Free\s+Tinker/i.test(text)) {
            return out('needs_init', 'Harvest Moon not initialized');
        }

        if (url.indexOf('/wallet') !== -1) {
            return out('wallet_loading_moon', 'Loading Harvest Moon panel...');
        }

        return out('loading', 'Waiting for Meteor SPA');
    } catch (err) {
        return JSON.stringify({ state: 'js_error', url: String(location.href || ''), detectedAccountId: null, screenText: '', detail: String(err && err.message ? err.message : err) });
    }
})();
        """.trimIndent()
    }

    fun buildClickHarvestScript(): String = """
(function() {
    if (String(location.origin || '').toLowerCase() !== 'https://wallet.meteorwallet.app') {
        return JSON.stringify({ clicked: false });
    }
    var btns = Array.prototype.slice.call(document.querySelectorAll('button:not([role="tab"]):not(.chakra-tabs__tab)'));
    for (var i = 0; i < btns.length; i++) {
        var b = btns[i];
        var txt = (b.innerText || b.textContent || '').trim();
        var s = window.getComputedStyle(b);
        if (/^\s*Harvest\s*$/i.test(txt) && !b.disabled && s && s.display !== 'none' && s.visibility !== 'hidden') {
            var rect = b.getBoundingClientRect();
            var opts = { bubbles: true, cancelable: true, view: window, clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2 };
            try { b.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch (e) {}
            try { b.dispatchEvent(new MouseEvent('mousedown', opts)); } catch (e) {}
            try { b.dispatchEvent(new PointerEvent('pointerup', opts)); } catch (e) {}
            try { b.dispatchEvent(new MouseEvent('mouseup', opts)); } catch (e) {}
            b.click();
            return JSON.stringify({ clicked: true });
        }
    }
    return JSON.stringify({ clicked: false });
})();
    """.trimIndent()
}
