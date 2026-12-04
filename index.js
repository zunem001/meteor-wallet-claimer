import fs from 'fs';
import path from 'path';
import dotenv from 'dotenv';
import TelegramBot from 'node-telegram-bot-api';
import chalk from 'chalk';
import { dataPath } from './utils/fsx.js';
import { loadAccounts, saveAccounts, loadSettings, saveSettings } from './utils/storage.js';
import { buildSecretAad, encrypt, requireSecretKey } from './utils/crypto.js';
import { getClaimTime, setClaimTime, copyClaimSchedule, removeClaimSchedule } from './utils/activity.js';
import { buildCard, dayOf } from './utils/card.js';
import { loadClaims, recordClaim, loadNotifyState, saveNotifyState } from './utils/history.js';
import { fetchVaultStatus } from './utils/nearRpc.js';
import { humanPause, jitteredPollSeconds, naturalRandomMs, nextClaimWithJitter } from './utils/jitter.js';
import { accountKeyOf, claimInBrowser, resolveSessionDir, sessionIdOf } from './utils/meteorBrowser.js';
import { startBridgeServer } from './utils/bridgeServer.js';
import { startSshTunnel } from './utils/sshTunnel.js';
import {
    LINE_MODE,
    log,
    logError,
    logSuccess,
    logWarning,
    updateProgress,
    updateStatus,
} from './utils/logger.js';

dotenv.config();

try {
    requireSecretKey();
} catch (error) {
    console.error(`FATAL: ${error.message}`);
    process.exit(1);
}

const processingAccounts = new Set();
const MAX_WALLETS_PER_USER = Math.max(1, Number(process.env.MAX_WALLETS_PER_USER) || 3);
const MAX_TOTAL_WALLETS = Math.max(10, Number(process.env.MAX_TOTAL_WALLETS) || 100);
const scheduleKeyOf = (acc) =>
    acc?.addedBy != null && String(acc.addedBy).trim() !== '' ? accountKeyOf(acc) : acc?.name;
const MAX_NAME_BYTES = 48;
const SETTING_LIMITS = { claimDelay: [30, 3600], postClaimDelay: [5000, 300000] };
const NOTIFY_MODES = ['card', 'each', 'problems'];
const MODE_LABELS = {
    card: '📋 Notifications: daily card',
    each: '🔔 Notifications: every claim',
    problems: '⚠️ Notifications: problems only',
};

let currentSettings = loadSettings();

const OWNER_ID = process.env.OWNER_ID ? Number(process.env.OWNER_ID) : null;
const isOwner = (id) => OWNER_ID !== null && id === OWNER_ID;
const isAllowed = (id) => {
    if (isOwner(id)) return true;
    const listed = String(process.env.ALLOWED_USERS || '')
        .split(',')
        .map((v) => Number(v.trim()))
        .filter((n) => Number.isFinite(n) && n > 0);
    if (listed.includes(id)) return true;
    try {
        return loadAccounts().some((a) => a.addedBy === id);
    } catch {
        return false;
    }
};

const esc = (s) => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
const HTML = { parse_mode: 'HTML' };
const clockOf = (when) => new Date(when).toISOString().slice(11, 16);
const moonFmt = (n) => (Math.round(n * 10000) / 10000).toLocaleString('en-US', { maximumFractionDigits: 4 });

const notifyMode = (settings = loadSettings()) =>
    NOTIFY_MODES.includes(settings.notifyMode)
        ? settings.notifyMode
        : settings.notificationsEnabled === false
            ? 'problems'
            : 'card';

process.on('unhandledRejection', (reason) => {
    console.error('Unhandled rejection:', reason?.message || reason);
});

const TELEGRAM_TOKEN = process.env.TELEGRAM_BOT_TOKEN?.trim();
const bot = TELEGRAM_TOKEN ? new TelegramBot(TELEGRAM_TOKEN, { polling: true }) : null;

if (bot) {
    if (!OWNER_ID) {
        console.warn('Warning: OWNER_ID is not set in .env — private Telegram commands will reject unrecognized users.');
    }
    let lastPollingLog = 0;
    bot.on('polling_error', (error) => {
        if (Date.now() - lastPollingLog < 60000) return;
        lastPollingLog = Date.now();
        console.error(`Telegram polling: ${error.code || 'error'} ${String(error.message || '').slice(0, 120)}`);
    });
} else {
    console.log('ℹ️ TELEGRAM_BOT_TOKEN not set — running in headless scheduler mode without Telegram bot.');
}

let lastSendFailure = 0;
function sendFailed(error) {
    if (Date.now() - lastSendFailure < 600000) return;
    lastSendFailure = Date.now();
    console.error(`Telegram message not delivered: ${String(error?.message || error).slice(0, 120)}`);
}

const quiet = (chatId, text) =>
    bot ? bot.sendMessage(chatId, text, { ...HTML, disable_notification: true }).catch((e) => { sendFailed(e); return null; }) : Promise.resolve(null);
const alertUser = (chatId, text) =>
    bot ? bot.sendMessage(chatId, text, HTML).catch((e) => { sendFailed(e); return null; }) : Promise.resolve(null);

function cardFor(chatId, header) {
    let accounts = [];
    try {
        accounts = loadAccounts();
    } catch { /* empty fallback */ }
    return buildCard({
        chatId,
        accounts,
        claims: loadClaims(),
        nextClaimOf: (name) => {
            const match = accounts.find((a) => a.name === name && a.addedBy === chatId);
            return match ? getClaimTime(scheduleKeyOf(match)) : getClaimTime(name);
        },
        header,
    });
}

let cardQueue = Promise.resolve();
function refreshDailyCard(chatId) {
    if (!bot) return Promise.resolve();
    cardQueue = cardQueue
        .then(async () => {
            const text = cardFor(chatId);
            const state = loadNotifyState();
            const today = dayOf(Date.now());
            const mine = state[chatId];
            if (mine?.day === today && mine.messageId) {
                try {
                    await bot.editMessageText(text, { chat_id: chatId, message_id: mine.messageId, ...HTML });
                    return;
                } catch (error) {
                    if (/not modified/i.test(error.message)) return;
                }
            }
            const sent = await quiet(chatId, text);
            if (sent) {
                state[chatId] = { day: today, messageId: sent.message_id };
                saveNotifyState(state);
            }
        })
        .catch((error) => console.error('Daily card update failed:', error.message));
    return cardQueue;
}

const failureStreaks = new Map();
const shouldAlert = (count) => count === 2 || count === 12 || (count > 12 && count % 72 === 0);

async function report(account, outcome) {
    if (!outcome) return;
    const chatId = account.addedBy;
    const name = esc(account.name);
    const streakKey = scheduleKeyOf(account);
    const problem = outcome.problem || (outcome.verdict?.state === 'failed' ? outcome.verdict.reason : null);

    if (problem) {
        const count = (failureStreaks.get(streakKey) || 0) + 1;
        failureStreaks.set(streakKey, count);
        if (bot && chatId && shouldAlert(count)) {
            const next = outcome.retryAt ? `Next try ${clockOf(outcome.retryAt)} UTC.` : 'Trying again automatically.';
            await alertUser(chatId, `⚠️ <b>${name}</b>: ${esc(problem)}.\n${count} tries in a row. ${next}`);
        }
        return;
    }

    const streak = failureStreaks.get(streakKey) || 0;
    failureStreaks.delete(streakKey);
    if (bot && streak >= 2 && chatId) {
        await quiet(chatId, `✅ <b>${name}</b> is claiming again.`);
    }
    if (!outcome.claimAttempted) return;

    const { verdict } = outcome;
    try {
        recordClaim({
            at: Date.now(),
            account: account.name,
            chatId,
            state: verdict.state === 'verified' ? 'verified' : 'unknown',
            how: verdict.how || null,
            claimed: Number.isFinite(verdict.claimed) ? verdict.claimed : null,
            balance: Number.isFinite(verdict.balance) ? verdict.balance : null,
        });
    } catch (error) {
        console.error('Claim history not saved:', error.message);
    }

    if (!bot || !chatId) return;
    const mode = notifyMode();
    if (mode === 'card') {
        await refreshDailyCard(chatId);
    } else if (mode === 'each') {
        const got = Number.isFinite(verdict.claimed) ? ` <b>+${moonFmt(verdict.claimed)} MOON</b>` : '';
        const balance = Number.isFinite(verdict.balance) ? `\nBalance ${moonFmt(verdict.balance)} MOON` : '';
        const next = outcome.nextAt ? `\nNext claim ${clockOf(outcome.nextAt)} UTC` : '';
        const unsure = verdict.state === 'verified' ? '' : '\n<i>Could not double-check this claim.</i>';
        await quiet(chatId, `✅ <b>${name}</b> harvested${got}${balance}${next}${unsure}`);
    }
}

// ---- Telegram Bot UI -----------------------------------------------------------------------------------------
const userStates = {};
const resetState = (chatId) => {
    if (userStates[chatId]) delete userStates[chatId];
};

const mainMenuKeyboard = {
    reply_markup: {
        inline_keyboard: [
            [{ text: '👥 Manage Accounts', callback_data: 'menu_accounts' }],
            [{ text: '⚙️ Settings', callback_data: 'menu_settings' }],
            [{ text: 'ℹ️ Status', callback_data: 'status' }],
        ],
    },
};

function nameProblem(name, otherAccounts) {
    if (!name) return '⚠️ The name cannot be empty. Choose another name:';
    if (Buffer.byteLength(name) > MAX_NAME_BYTES) return '⚠️ That name is too long (max 48 bytes). Choose a shorter one:';
    if (otherAccounts.some((a) => sessionIdOf(a.name) === sessionIdOf(name))) {
        return '⚠️ An account with this name (or a very similar one) already exists. Choose another name:';
    }
    return null;
}

if (bot) {
    bot.onText(/\/start/, (msg) => {
        try {
            if (msg.chat.type !== 'private') return;
            if (!isAllowed(msg.chat.id)) {
                bot.sendMessage(msg.chat.id, '🔒 This bot is private.').catch(() => {});
                return;
            }
            resetState(msg.chat.id);
            bot.sendMessage(msg.chat.id, 'Welcome to Meteor Wallet Harvest Moon Claimer! ☄️\nSelect an option below:', mainMenuKeyboard).catch(() => {});
        } catch (error) {
            console.error('Start handler failed:', error.message);
        }
    });

    bot.on('message', async (msg) => {
        try {
            await handleInput(msg);
        } catch (error) {
            console.error('Message handler failed:', error.message);
        }
    });

    bot.on('callback_query', async (callbackQuery) => {
        try {
            await handleCallback(callbackQuery);
        } catch (error) {
            console.error('Button handler failed:', error.message);
        }
        bot.answerCallbackQuery(callbackQuery.id).catch(() => {});
    });
}

async function handleInput(msg) {
    const chatId = msg.chat.id;
    const text = msg.text;
    if (!userStates[chatId] || (text && text.startsWith('/'))) return;
    if (!isAllowed(chatId)) return resetState(chatId);
    if (!text) {
        bot.sendMessage(chatId, '⚠️ Please send text, or click Back.').catch(() => {});
        return;
    }

    const state = userStates[chatId];

    if (state.step === 'WAITING_FOR_SECRET') {
        try { await bot.deleteMessage(chatId, msg.message_id); } catch { /* ignore delete failure */ }

        const secret = text.trim();
        const words = secret.split(/\s+/);
        const looksLikeSeed = words.length >= 12;
        const looksLikeKey = /^(?:ed25519:)?[1-9A-HJ-NP-Za-km-z]{40,120}$/.test(secret);
        if (!looksLikeSeed && !looksLikeKey) {
            bot.sendMessage(chatId, '⚠️ Invalid NEAR Private Key or 12/24-word Secret Phrase. Please try again.').catch(() => {});
            return;
        }

        const encrypted = encrypt(secret);
        if (!encrypted) {
            bot.sendMessage(chatId, '❌ Encryption failed. Check BOT_SECRET_KEY.').catch(() => {});
            resetState(chatId);
            return;
        }

        state.temp.encrypted = encrypted;
        state.step = 'WAITING_FOR_NAME';
        bot.sendMessage(chatId, '✅ Secret encrypted!\n\nNow enter a <b>Name</b> for this account (e.g., "Main Meteor"):', HTML).catch(() => {});
    } else if (state.step === 'WAITING_FOR_NAME') {
        const name = text.trim();
        const accounts = loadAccounts();
        const problem = nameProblem(name, accounts);
        if (problem) {
            bot.sendMessage(chatId, problem).catch(() => {});
            return;
        }
        state.temp.name = name;
        state.step = 'WAITING_FOR_ACCOUNT_ID';
        bot.sendMessage(
            chatId,
            'Optional: enter the <b>NEAR Account ID</b> (e.g., <code>alice.near</code>) for zero-browser RPC pre-checks, or send <code>skip</code> to auto-detect on first login:',
            HTML
        ).catch(() => {});
    } else if (state.step === 'WAITING_FOR_ACCOUNT_ID') {
        const rawId = text.trim().toLowerCase();
        const accountId = rawId === 'skip' || rawId === '-' ? null : rawId;
        if (accountId && !/^(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64})$/.test(accountId)) {
            bot.sendMessage(chatId, '⚠️ Invalid NEAR account ID format (expected e.g. <code>alice.near</code> or <code>skip</code>):', HTML).catch(() => {});
            return;
        }

        const accounts = loadAccounts();
        const problem = nameProblem(state.temp.name, accounts);
        if (problem) {
            bot.sendMessage(chatId, problem, mainMenuKeyboard).catch(() => {});
            resetState(chatId);
            return;
        }

        try {
            removeClaimSchedule(state.temp.name);
        } catch {
            bot.sendMessage(chatId, '❌ Cannot safely update schedule; account not added.', mainMenuKeyboard).catch(() => {});
            resetState(chatId);
            return;
        }

        accounts.push({
            name: state.temp.name,
            authType: 'key',
            encrypted: state.temp.encrypted,
            accountId,
            addedBy: chatId,
        });

        if (saveAccounts(accounts)) {
            bot.sendMessage(chatId, `🎉 Account <b>${esc(state.temp.name)}</b> added!`, { ...HTML, ...mainMenuKeyboard }).catch(() => {});
        } else {
            bot.sendMessage(chatId, '❌ Failed to save account.', mainMenuKeyboard).catch(() => {});
        }
        resetState(chatId);
    } else if (state.step === 'WAITING_FOR_NEAR_ID_EDIT') {
        const accountId = text.trim().toLowerCase();
        if (!/^(?:[a-z0-9_-]+(?:\.[a-z0-9_-]+)*\.(?:near|tg)|[0-9a-f]{64})$/.test(accountId)) {
            bot.sendMessage(chatId, '⚠️ Invalid NEAR account ID format. Send e.g. <code>alice.near</code>:', HTML).catch(() => {});
            return;
        }
        const accounts = loadAccounts();
        const account = accounts.find((a) => a.name === state.temp.accName && a.addedBy === chatId);
        if (!account) {
            bot.sendMessage(chatId, '❌ Account not found.', mainMenuKeyboard).catch(() => {});
            resetState(chatId);
            return;
        }
        account.accountId = accountId;
        if (saveAccounts(accounts)) {
            bot.sendMessage(chatId, `✅ NEAR ID for <b>${esc(account.name)}</b> set to <code>${esc(accountId)}</code>.`, { ...HTML, ...mainMenuKeyboard }).catch(() => {});
        } else {
            bot.sendMessage(chatId, '❌ Failed to save NEAR ID.', mainMenuKeyboard).catch(() => {});
        }
        resetState(chatId);
    } else if (state.step === 'WAITING_FOR_RENAME') {
        const newName = text.trim();
        const accounts = loadAccounts();
        const account = accounts.find((a) => a.name === state.temp.oldName && a.addedBy === chatId);
        if (!account) {
            bot.sendMessage(chatId, '❌ Account not found anymore.', mainMenuKeyboard).catch(() => {});
            resetState(chatId);
            return;
        }
        const problem = nameProblem(newName, accounts.filter((a) => a !== account));
        if (problem) {
            bot.sendMessage(chatId, problem).catch(() => {});
            return;
        }
        if (processingAccounts.has(account.name)) {
            bot.sendMessage(chatId, '⏳ This account is being checked. Try renaming again shortly.').catch(() => {});
            return;
        }
        const oldName = account.name;
        try {
            copyClaimSchedule(oldName, newName);
        } catch {
            bot.sendMessage(chatId, '❌ Cannot safely update schedule; account not renamed.').catch(() => {});
            return;
        }
        account.name = newName;
        if (saveAccounts(accounts)) {
            try {
                if (oldName !== newName) removeClaimSchedule(oldName);
            } catch (error) {
                console.error('Old schedule cleanup failed:', error.message);
            }
            bot.sendMessage(chatId, `✅ Renamed to <b>${esc(newName)}</b>!`, { ...HTML, ...mainMenuKeyboard }).catch(() => {});
        } else {
            bot.sendMessage(chatId, '❌ Failed to update name.', mainMenuKeyboard).catch(() => {});
        }
        resetState(chatId);
    }
}

async function handleCallback(callbackQuery) {
    const msg = callbackQuery.message;
    if (!msg) return;
    const chatId = msg.chat.id;
    const data = callbackQuery.data || '';

    if (msg.chat.type !== 'private' || !isAllowed(chatId)) {
        await bot.answerCallbackQuery(callbackQuery.id, { text: '🔒 This bot is private.', show_alert: true });
        return;
    }
    if ((data.startsWith('setting_') || data === 'toggle_notifications' || data === 'menu_settings') && !isOwner(chatId)) {
        await bot.answerCallbackQuery(callbackQuery.id, { text: '🔒 Only the owner can change settings.', show_alert: true });
        return;
    }

    if (data === 'menu_main') {
        resetState(chatId);
        bot.editMessageText('Welcome to Meteor Wallet Harvest Moon Claimer! ☄️\nSelect an option below:', {
            chat_id: chatId,
            message_id: msg.message_id,
            ...mainMenuKeyboard,
        }).catch(() => {});
    } else if (data === 'menu_accounts') {
        showAccountsMenu(chatId, msg.message_id);
    } else if (data === 'menu_settings') {
        showSettingsMenu(chatId, msg.message_id);
    } else if (data === 'status') {
        const header = `📊 <b>Status</b> · checking every ${loadSettings().claimDelay || 300}s`;
        bot.sendMessage(chatId, cardFor(chatId, header), HTML).catch(() => {});
    } else if (data === 'add_account_flow') {
        bot.editMessageText(
            '➕ <b>Add Meteor Account</b>\n\nChoose how to connect your existing wallet:',
            {
                chat_id: chatId,
                message_id: msg.message_id,
                ...HTML,
                reply_markup: {
                    inline_keyboard: [
                        [{ text: '🔑 Private Key / Seed Phrase', callback_data: 'add_account_key' }],
                        [{ text: '🖥️ Local Browser Login Guide', callback_data: 'add_account_session_guide' }],
                        [{ text: '🔙 Back', callback_data: 'menu_accounts' }],
                    ],
                },
            }
        ).catch(() => {});
    } else if (data === 'add_account_key') {
        userStates[chatId] = { step: 'WAITING_FOR_SECRET', temp: {} };
        bot.sendMessage(
            chatId,
            '🔑 <b>Paste NEAR Private Key or Secret Phrase</b>\n\nSend your <code>ed25519:...</code> private key or 12/24-word recovery phrase below.\n<i>Your message will be deleted immediately and stored AES-256 encrypted.</i>',
            HTML
        ).catch(() => {});
    } else if (data === 'add_account_session_guide') {
        bot.sendMessage(
            chatId,
            '🖥️ <b>Local Browser Login (No Key Sent to Telegram)</b>\n\nRun this on your machine inside the project folder:\n<code>npm run login -- "Main Meteor" alice.near</code>\n\nImport &amp; unlock your wallet in the Chromium window that opens, then press Enter in the terminal.',
            HTML
        ).catch(() => {});
    } else if (data.startsWith('manage_acc_')) {
        const accName = data.replace('manage_acc_', '');
        const account = loadAccounts().find((a) => a.name === accName);
        if (!account || account.addedBy !== chatId) {
            await bot.answerCallbackQuery(callbackQuery.id, { text: '❌ Access denied or account not found.', show_alert: true });
            showAccountsMenu(chatId, msg.message_id);
            return;
        }
        showSingleAccountMenu(chatId, msg.message_id, account);
    } else if (data.startsWith('check_acc_')) {
        const accName = data.replace('check_acc_', '');
        const account = loadAccounts().find((a) => a.name === accName);
        if (!account || account.addedBy !== chatId) {
            await bot.answerCallbackQuery(callbackQuery.id, { text: '❌ Access denied.', show_alert: true });
            return;
        }
        const key = scheduleKeyOf(account);
        if (processingAccounts.has(key)) {
            await bot.answerCallbackQuery(callbackQuery.id, { text: '⏳ Already checking this account.', show_alert: true });
            return;
        }
        removeClaimSchedule(key);
        await bot.answerCallbackQuery(callbackQuery.id, { text: `🔄 Checking ${accName} now...` });
        processingAccounts.add(key);
        processAccount(account)
            .catch((e) => logError(accName, e.message))
            .finally(() => processingAccounts.delete(key));
    } else if (data.startsWith('nearid_acc_')) {
        const accName = data.replace('nearid_acc_', '');
        const account = loadAccounts().find((a) => a.name === accName);
        if (!account || account.addedBy !== chatId) {
            await bot.answerCallbackQuery(callbackQuery.id, { text: '❌ Access denied.', show_alert: true });
            return;
        }
        userStates[chatId] = { step: 'WAITING_FOR_NEAR_ID_EDIT', temp: { accName } };
        bot.sendMessage(chatId, `🔗 Send the NEAR Account ID for <b>${esc(accName)}</b> (e.g. <code>alice.near</code>):`, HTML).catch(() => {});
    } else if (data.startsWith('del_acc_')) {
        const accName = data.replace('del_acc_', '');
        const accounts = loadAccounts();
        const account = accounts.find((a) => a.name === accName);
        if (!account || account.addedBy !== chatId) {
            await bot.answerCallbackQuery(callbackQuery.id, { text: '❌ Access denied.', show_alert: true });
            return;
        }
        const key = scheduleKeyOf(account);
        if (processingAccounts.has(key)) {
            await bot.answerCallbackQuery(callbackQuery.id, { text: 'Account is being checked; try again shortly.', show_alert: true });
            return;
        }
        const next = accounts.filter((a) => a !== account);
        if (saveAccounts(next)) {
            try { removeClaimSchedule(key); } catch (error) { console.error('Schedule cleanup failed:', error.message); }
            await bot.answerCallbackQuery(callbackQuery.id, { text: `Account ${accName} deleted` });
            showAccountsMenu(chatId, msg.message_id);
        }
    } else if (data.startsWith('ren_acc_')) {
        const accName = data.replace('ren_acc_', '');
        const account = loadAccounts().find((a) => a.name === accName);
        if (!account || account.addedBy !== chatId) {
            await bot.answerCallbackQuery(callbackQuery.id, { text: '❌ Access denied.', show_alert: true });
            return;
        }
        userStates[chatId] = { step: 'WAITING_FOR_RENAME', temp: { oldName: accName } };
        bot.sendMessage(chatId, `✏️ Enter a new name for <b>${esc(accName)}</b>:`, HTML).catch(() => {});
    } else if (data.startsWith('setting_')) {
        const settingKey = data.replace('setting_', '');
        const limits = SETTING_LIMITS[settingKey];
        if (!limits) return;
        const sentMsg = await bot.sendMessage(chatId, `Enter new value for ${settingKey} (${limits[0]} to ${limits[1]}):`, {
            reply_markup: { force_reply: true },
        });
        const listener = bot.onReplyToMessage(chatId, sentMsg.message_id, (reply) => {
            bot.removeReplyListener(listener);
            const newValue = parseInt(reply.text, 10);
            if (!Number.isNaN(newValue) && newValue >= limits[0] && newValue <= limits[1]) {
                currentSettings = loadSettings();
                currentSettings[settingKey] = newValue;
                saveSettings(currentSettings);
                bot.sendMessage(chatId, `✅ ${settingKey} updated to ${newValue}`).catch(() => {});
            } else {
                bot.sendMessage(chatId, `❌ Please send a number from ${limits[0]} to ${limits[1]}.`).catch(() => {});
            }
        });
    } else if (data === 'toggle_notifications') {
        currentSettings = loadSettings();
        const next = NOTIFY_MODES[(NOTIFY_MODES.indexOf(notifyMode(currentSettings)) + 1) % NOTIFY_MODES.length];
        currentSettings.notifyMode = next;
        currentSettings.notificationsEnabled = next !== 'problems';
        saveSettings(currentSettings);
        showSettingsMenu(chatId, msg.message_id);
    }
}

function showAccountsMenu(chatId, messageId) {
    const userAccounts = loadAccounts().filter((acc) => acc.addedBy === chatId);
    const keyboard = userAccounts.map((acc) => [{ text: `${acc.name} ⚙️`, callback_data: `manage_acc_${acc.name}` }]);
    keyboard.push([{ text: '➕ Add Account', callback_data: 'add_account_flow' }]);
    keyboard.push([{ text: '🔙 Back', callback_data: 'menu_main' }]);

    bot.editMessageText(`👥 <b>Account Management</b>\nYou have ${userAccounts.length} account(s).`, {
        chat_id: chatId,
        message_id: messageId,
        ...HTML,
        reply_markup: { inline_keyboard: keyboard },
    }).catch(() => {});
}

function showSingleAccountMenu(chatId, messageId, account) {
    const accName = account.name;
    const keyboard = [
        [
            { text: '🔄 Check Now', callback_data: `check_acc_${accName}` },
            { text: '🔗 Set NEAR ID', callback_data: `nearid_acc_${accName}` },
        ],
        [
            { text: '✏️ Rename', callback_data: `ren_acc_${accName}` },
            { text: '❌ Delete', callback_data: `del_acc_${accName}` },
        ],
        [{ text: '🔙 Back to Accounts', callback_data: 'menu_accounts' }],
    ];

    const idInfo = account.accountId ? `\nNEAR ID: <code>${esc(account.accountId)}</code>` : '\nNEAR ID: <i>auto-detect pending</i>';
    bot.editMessageText(`👤 <b>Manage Account:</b> ${esc(accName)}${idInfo}`, {
        chat_id: chatId,
        message_id: messageId,
        ...HTML,
        reply_markup: { inline_keyboard: keyboard },
    }).catch(() => {});
}

function showSettingsMenu(chatId, messageId) {
    const settings = loadSettings();
    const keyboard = [
        [{ text: `Claim Delay: ${settings.claimDelay}s`, callback_data: 'setting_claimDelay' }],
        [{ text: `Post Claim Delay: ${settings.postClaimDelay}ms`, callback_data: 'setting_postClaimDelay' }],
        [{ text: MODE_LABELS[notifyMode(settings)], callback_data: 'toggle_notifications' }],
        [{ text: '🔙 Back', callback_data: 'menu_main' }],
    ];

    bot.editMessageText('⚙️ Settings:\nClick a setting to change it.', {
        chat_id: chatId,
        message_id: messageId,
        reply_markup: { inline_keyboard: keyboard },
    }).catch(() => {});
}

// ---- Scheduler & Claim Loop ----------------------------------------------------------------------------------
function persistDetectedAccountId(account, accountId) {
    if (!accountId) return;
    try {
        const accounts = loadAccounts();
        const key = scheduleKeyOf(account);
        const target = accounts.find((a) => scheduleKeyOf(a) === key);
        if (target && !target.accountId) {
            target.accountId = accountId;
            saveAccounts(accounts);
            logSuccess(account.name, `Detected NEAR account: ${accountId}`);
        }
    } catch (error) {
        logWarning(account.name, `Could not save detected NEAR ID: ${error.message}`);
    }
}

async function processAccount(account, { force = false } = {}) {
    const key = scheduleKeyOf(account);
    const settings = loadSettings();
    if (!force) {
        let claimTime;
        try {
            claimTime = getClaimTime(key);
        } catch (error) {
            logError(account.name, `Cannot read claim schedule: ${error.message}`);
            return false;
        }
        if (claimTime && Date.now() < new Date(claimTime).getTime()) {
            return false;
        }

        // Stage 2: On-chain NEAR RPC pre-check avoids launching Playwright while vault is still filling.
        if (account.accountId) {
            try {
                const rpcStatus = await fetchVaultStatus(account.accountId);
                if (rpcStatus.initialized && !rpcStatus.isReady) {
                    const scheduledAt = nextClaimWithJitter(rpcStatus.nextClaimAtMs, settings, rpcStatus.capacityMs);
                    const jitterMin = Math.round((scheduledAt - rpcStatus.nextClaimAtMs) / 60000);
                    setClaimTime(key, scheduledAt);
                    log(
                        account.name,
                        `⏳ Vault ${rpcStatus.fillPercent}% full (${rpcStatus.estimatedInStorageMoon.toFixed(4)} MOON) — skipping browser (+${jitterMin}m human jitter)`
                    );
                    return false;
                }
            } catch (error) {
                logWarning(account.name, `RPC pre-check failed (${error.message}); falling back to browser check.`);
            }
        }
    }

    if (!force) {
        // Soft random pre-launch pause so scheduled claims never start on a whole-second boundary
        await humanPause(2500, 14000);
    }
    log(account.name, '🚀 Starting Harvest Moon check...');

    const outcome = await claimInBrowser(account, { settings });

    if (outcome?.detectedAccountId && !account.accountId) {
        persistDetectedAccountId(account, outcome.detectedAccountId);
    }

    if (outcome?.retryAt) {
        setClaimTime(key, outcome.retryAt);
    } else if (outcome?.nextAt) {
        setClaimTime(key, outcome.nextAt);
    }

    await report(account, outcome);
    return true;
}

let lastHeartbeat = 0;
function heartbeat(accounts) {
    if (!LINE_MODE || Date.now() - lastHeartbeat < 3600000) return;
    lastHeartbeat = Date.now();
    const next = accounts
        .map((a) => ({ name: a.name, at: getClaimTime(scheduleKeyOf(a)) }))
        .filter((a) => a.at)
        .sort((a, b) => new Date(a.at) - new Date(b.at))[0];
    log('Claimer', `Running: ${accounts.length} accounts, next claim ${next ? `${next.name} at ${clockOf(next.at)} UTC` : 'due now'}`);
}

async function runConcurrencyLoop() {
    const MAX_CONCURRENT = Math.max(1, Math.min(5, Number(process.env.MAX_CONCURRENT) || 2));

    while (true) {
        let accounts;
        try {
            accounts = loadAccounts();
        } catch (error) {
            console.error('Cannot read accounts; retrying without changing data:', error.message);
            await new Promise((resolve) => setTimeout(resolve, 30000));
            continue;
        }

        if (accounts.length === 0) {
            updateStatus('No accounts found — add one via Telegram or `npm run login`');
            await new Promise((resolve) => setTimeout(resolve, 5000));
            continue;
        }

        updateProgress(0, accounts.length);
        updateStatus(`Checking ${accounts.length} accounts (Max Concurrent: ${MAX_CONCURRENT})`);
        heartbeat(accounts);

        // Process accounts sequentially with natural inter-account stagger whenever a browser session ran,
        // so multiple wallets on the same PC never claim side-by-side at the same timestamp.
        let launchedPrevBrowser = false;
        for (let i = 0; i < accounts.length; i++) {
            const account = accounts[i];
            const key = scheduleKeyOf(account);
            const current = loadAccounts().find((a) => scheduleKeyOf(a) === key);
            if (current && !processingAccounts.has(key)) {
                if (launchedPrevBrowser) {
                    const gapMs = naturalRandomMs(35_000, 125_000);
                    log('Claimer', `⏸ Staggering next wallet by ${Math.round(gapMs / 1000)}s...`);
                    await new Promise((r) => setTimeout(r, gapMs));
                }
                processingAccounts.add(key);
                try {
                    launchedPrevBrowser = Boolean(await processAccount(current));
                } catch (error) {
                    launchedPrevBrowser = false;
                    console.error('Account processing failed:', error?.message || 'unknown error');
                } finally {
                    processingAccounts.delete(key);
                }
            }
            updateProgress(i + 1, accounts.length);
            updateStatus('Checking accounts (includes RPC & scheduled skips)');
        }

        const settings = loadSettings();
        const delaySeconds = jitteredPollSeconds(settings.claimDelay || 300);
        if (LINE_MODE) {
            await new Promise((resolve) => setTimeout(resolve, delaySeconds * 1000));
            continue;
        }
        console.log('\n');
        for (let i = delaySeconds; i > 0; i--) {
            if (i % 30 === 0 || i < 10) {
                process.stdout.write(chalk.green(`\rNext run in: ⏳ ${chalk.red.bold(i)}s remaining... `));
            }
            await new Promise((resolve) => setTimeout(resolve, 1000));
        }
        console.log('\nStarting next run...\n');
    }
}

if (process.env.BRIDGE_PORT && process.env.BRIDGE_SECRET) {
    startBridgeServer({
        port: Number(process.env.BRIDGE_PORT),
        host: process.env.BRIDGE_HOST || '127.0.0.1',
        secret: process.env.BRIDGE_SECRET,
        getAccounts: () => loadAccounts(),
        isProcessing: (acc) => processingAccounts.has(scheduleKeyOf(acc)),
        getClaimTime: (acc) => getClaimTime(scheduleKeyOf(acc)),
        maxWalletsPerUser: MAX_WALLETS_PER_USER,
        requireOwnerId: process.env.BRIDGE_REQUIRE_OWNER_ID !== 'false',
        requireSignature: process.env.BRIDGE_REQUIRE_SIGNATURE !== 'false',
        triggerAccount: async (acc) => {
            const key = scheduleKeyOf(acc);
            if (processingAccounts.has(key)) return;
            processingAccounts.add(key);
            try {
                await processAccount(acc, { force: true });
            } finally {
                processingAccounts.delete(key);
            }
        },
        enrollAccount: async ({ ownerId, name, accountId, secret }) => {
            const effectiveOwner = ownerId ?? OWNER_ID ?? null;
            const aad = buildSecretAad(effectiveOwner, accountId || name);
            const encrypted = encrypt(secret, aad);
            if (!encrypted) {
                throw Object.assign(new Error('Encryption failed on worker'), { status: 500 });
            }
            const accounts = loadAccounts();
            const ownerFilter = (a) => (ownerId !== null ? String(a.addedBy ?? '') === ownerId : true);
            const userAccounts = accounts.filter(ownerFilter);
            let existingIdx = accounts.findIndex(
                (a) =>
                    ownerFilter(a) &&
                    ((accountId && a.accountId?.toLowerCase() === accountId.toLowerCase()) ||
                        sessionIdOf(a.name) === sessionIdOf(name))
            );
            // Upgrade unowned legacy entry (added before multi-user isolation) instead of duplicating it
            let migratedLegacyKey = null;
            if (existingIdx < 0 && ownerId !== null && accountId) {
                const legacyIdx = accounts.findIndex(
                    (a) => (a.addedBy === null || a.addedBy === undefined || String(a.addedBy).trim() === '') &&
                        a.accountId?.toLowerCase() === accountId.toLowerCase()
                );
                if (legacyIdx >= 0) {
                    existingIdx = legacyIdx;
                    migratedLegacyKey = scheduleKeyOf(accounts[legacyIdx]);
                }
            }

            let entry;
            if (existingIdx >= 0) {
                const existing = accounts[existingIdx];
                const key = scheduleKeyOf(existing);
                if (processingAccounts.has(key)) {
                    throw Object.assign(new Error(`Account "${existing.name}" is currently being processed`), { status: 409 });
                }
                const nextOwner = migratedLegacyKey ? effectiveOwner : (existing.addedBy ?? effectiveOwner);
                const nextAccountId = accountId || existing.accountId || null;
                const reEncrypted = encrypt(secret, buildSecretAad(nextOwner, nextAccountId || existing.name));
                entry = {
                    ...existing,
                    name: migratedLegacyKey ? name : existing.name,
                    authType: 'key',
                    encrypted: reEncrypted || encrypted,
                    accountId: nextAccountId,
                    addedBy: nextOwner,
                };
                accounts[existingIdx] = entry;
            } else {
                if (ownerId !== null && userAccounts.length >= MAX_WALLETS_PER_USER) {
                    throw Object.assign(
                        new Error(`Auto-claim limit reached (max ${MAX_WALLETS_PER_USER} wallets per user). Disable one wallet first.`),
                        { status: 403 }
                    );
                }
                if (accounts.length >= MAX_TOTAL_WALLETS) {
                    throw Object.assign(
                        new Error('Worker capacity reached. Please try again later.'),
                        { status: 503 }
                    );
                }
                entry = {
                    name,
                    authType: 'key',
                    encrypted,
                    accountId: accountId || null,
                    addedBy: effectiveOwner,
                };
                accounts.push(entry);
            }

            if (!saveAccounts(accounts)) {
                throw Object.assign(new Error('Failed to save accounts on worker'), { status: 500 });
            }
            const key = scheduleKeyOf(entry);
            try {
                removeClaimSchedule(key);
                if (migratedLegacyKey && migratedLegacyKey !== key) {
                    removeClaimSchedule(migratedLegacyKey);
                }
            } catch { /* ignore schedule cleanup failure */ }

            if (!processingAccounts.has(key)) {
                processingAccounts.add(key);
                processAccount(entry, { force: false })
                    .catch((err) => logError(entry.name, `Initial check failed: ${err.message}`))
                    .finally(() => processingAccounts.delete(key));
            }
            return entry;
        },
        removeAccount: async ({ ownerId, accountId, name }) => {
            const accounts = loadAccounts();
            const ownerFilter = (a) => (ownerId !== null ? String(a.addedBy ?? '') === ownerId : true);
            const match = accounts.find(
                (a) =>
                    ownerFilter(a) &&
                    ((accountId && a.accountId?.toLowerCase() === accountId.toLowerCase()) ||
                        (name && a.name === name))
            );
            if (!match) {
                throw Object.assign(new Error('Account not found on worker'), { status: 404 });
            }
            const key = scheduleKeyOf(match);
            if (processingAccounts.has(key)) {
                throw Object.assign(new Error(`Account "${match.name}" is currently being processed`), { status: 409 });
            }
            const next = accounts.filter((a) => a !== match);
            if (!saveAccounts(next)) {
                throw Object.assign(new Error('Failed to save accounts on worker'), { status: 500 });
            }
            try {
                removeClaimSchedule(key);
            } catch { /* ignore schedule cleanup failure */ }
            try {
                const sessionDir = resolveSessionDir(match);
                fs.rmSync(sessionDir, { recursive: true, force: true });
            } catch { /* ignore session cleanup failure */ }
            return { removed: true, name: match.name };
        },
        onLog: (msg) => log('Bridge', msg),
    })
        .then((bridge) => {
            const tunnelTarget = process.env.TUNNEL_SSH_TARGET?.trim();
            if (tunnelTarget) {
                startSshTunnel({
                    target: tunnelTarget,
                    localHost: process.env.BRIDGE_HOST || '127.0.0.1',
                    localPort: bridge.port,
                    remotePort: Number(process.env.TUNNEL_REMOTE_PORT) || bridge.port,
                    onLog: (msg) => log('Tunnel', msg),
                });
            }
        })
        .catch((err) => logError('Bridge', `Failed to start HTTP bridge: ${err.message}`));
}

runConcurrencyLoop();
