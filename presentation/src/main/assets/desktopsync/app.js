// Desktop Sync dashboard. Talks to the DesktopSyncServer running on the
// Kompakt. A browser pairs once with the six-digit code the phone shows and keeps its own
// token: in an Authorization header for every API call, and in a cookie the phone sets
// (which this script cannot read) for pictures, sound, video, downloads and the WebSocket.
// No token ever goes in an address.

/* ── Theme ─────────────────────────────────────────────────────────────────────
 * auto | light | dark, persisted per browser. "auto" is resolved to a concrete
 * value here rather than left to a CSS media query, so an explicit choice always
 * beats the system setting without needing a specificity fight in the stylesheet. */
const THEMES = ['auto', 'light', 'dark'];
const darkQuery = window.matchMedia('(prefers-color-scheme: dark)');
let themePref = localStorage.getItem('theme') || 'auto';
if (!THEMES.includes(themePref)) themePref = 'auto';

function themeLabel() {
  return themePref === 'auto' ? 'Auto' : (themePref === 'dark' ? 'Dark' : 'Light');
}

function applyTheme() {
  const resolved = themePref === 'auto' ? (darkQuery.matches ? 'dark' : 'light') : themePref;
  document.documentElement.dataset.theme = resolved;
  // The label lives in the settings panel now, which only exists while it is open.
  const label = document.getElementById('themeValue');
  if (label) label.textContent = themeLabel();
}

function cycleTheme() {
  themePref = THEMES[(THEMES.indexOf(themePref) + 1) % THEMES.length];
  localStorage.setItem('theme', themePref);
  applyTheme();
}

// Follow the OS live, but only while the preference actually is "auto"
darkQuery.addEventListener('change', () => { if (themePref === 'auto') applyTheme(); });
applyTheme();

/*
 * This browser's own token, from whatever a pairing code got us last time. The bookmark is
 * just the host, and no token sits in browser history.
 */
const STORED_TOKEN_KEY = 'kotozute.token';
function storedToken() {
  try { return localStorage.getItem(STORED_TOKEN_KEY) || ''; } catch { return ''; }
}
function rememberToken(t) {
  try { localStorage.setItem(STORED_TOKEN_KEY, t); } catch { /* private window: this session only */ }
}
let token = storedToken();
// An old bookmark or launcher may still carry ?token=. It is not used (the phone no longer
// takes a token from an address), only taken out of the address bar and history.
if (new URLSearchParams(location.search).has('token')) {
  try { history.replaceState(null, '', location.pathname); } catch { /* not fatal */ }
}

/*
 * Once per load, before anything else asks the phone: the phone sets the cookie that lets
 * pictures, sound, video, downloads and the WebSocket in. A browser that still holds the one
 * token every browser shared before gets a token of its own here, and keeps that instead.
 */
async function startSession() {
  if (!token) return;
  try {
    const res = await api('/api/session', { method: 'POST' });
    if (!res.ok) return;
    const body = await res.json().catch(() => ({}));
    if (body && body.token) {
      token = body.token;
      rememberToken(token);
    }
  } catch { /* offline: the polls and the socket try again */ }
}
// Asked once; everything that talks to the phone at load waits for it.
const sessionReady = startSession();

/* ── Installing this as an app ─────────────────────────────────────────────────
 * The manifest carries no token: an installed window shares this browser's storage.
 *
 * The Install button appears only when the browser offers it — Chromium fires
 * beforeinstallprompt, Firefox has no equivalent and installs through its own menu,
 * so there is nothing to show there rather than a button that lies. */
(function setUpInstall() {
  let deferred = null;
  const installBtn = document.getElementById('installBtn');
  window.addEventListener('beforeinstallprompt', e => {
    e.preventDefault();
    deferred = e;
    if (installBtn) installBtn.hidden = false;
  });
  if (installBtn) {
    installBtn.addEventListener('click', async () => {
      if (!deferred) return;
      deferred.prompt();
      await deferred.userChoice;
      deferred = null;
      installBtn.hidden = true;
    });
  }
  window.addEventListener('appinstalled', () => { if (installBtn) installBtn.hidden = true; });

  /* Keeping this as an app on the computer. Three different answers, because the
   * platforms give three different ones — and none of them is the manifest, which no
   * browser will act on over plain HTTP.
   *
   * Linux gets a launcher file with this phone's address in it, which prefers a Chromium
   * browser in app mode and falls back to opening the default browser. Windows and macOS
   * get told where their own browser already hides the same feature: Chromium's "Create
   * shortcut / Install as app" makes a proper window over plain HTTP, unlike install
   * prompts. Safari's is "Add to Dock". */
  const panel = document.getElementById('launcherPanel');
  const agent = navigator.userAgent;
  const platform = (navigator.userAgentData && navigator.userAgentData.platform) || navigator.platform || '';
  const isAndroid = /android/i.test(agent);
  const isLinux = /linux/i.test(platform) && !isAndroid;
  const isMac = /mac/i.test(platform);
  const chromium = !!window.chrome || /Chrome|Chromium|Edg|Brave|Vivaldi|OPR/.test(agent);

  function launcherHelp() {
    if (isLinux) {
      return '<h2>Keep this in your applications menu</h2>' +
        '<p>The launcher below has this phone\'s address in it. It opens a window of its own ' +
        'where it can, and your usual browser where it cannot.</p>' +
        '<p><a class="dl" href="/desktop-entry" ' +
        'download="messaging.desktop">Download launcher</a></p>' +
        '<p>Save it to <code>~/.local/share/applications/</code> and it appears with your ' +
        'other apps.</p>';
    }
    if (chromium) {
      const menu = isMac ? '⋮ menu → Cast, Save and Share' : '⋮ menu → Save and share';
      return '<h2>Keep this as an app</h2>' +
        '<p>Your browser can do this without anything to download: <b>' + menu + ' → ' +
        'Create shortcut…</b>, and tick <b>Open as window</b>. Edge calls it ' +
        '<b>Apps → Install this site as an app</b>.</p>' +
        '<p>You get a window with no tabs or address bar, and an entry in your ' +
        (isMac ? 'Dock and Launchpad' : 'Start menu and taskbar') + '.</p>';
    }
    if (isMac) {
      return '<h2>Keep this as an app</h2>' +
        '<p>In Safari: <b>File → Add to Dock</b>. It becomes a window of its own with an ' +
        'icon in the Dock.</p>';
    }
    return '<h2>Keep this to hand</h2>' +
      '<p>Bookmark this page — the address stays the same. Chrome, Edge and ' +
      'Brave can go further: <b>Create shortcut… → Open as window</b> gives it a window ' +
      'and a menu entry of its own.</p>';
  }

  // Reachable from the settings panel, which is where this lives now.
  window.showLauncherHelp = () => {
    if (!panel) return;
    panel.innerHTML = launcherHelp() + '<button type="button" class="close">Close</button>';
    panel.hidden = false;
    panel.querySelector('.close').addEventListener('click', () => { panel.hidden = true; });
  };

  // The launcher had its own header button until it moved into the settings menu. The
  // dismiss-on-outside-click stays, keyed on the panel alone.
  if (panel) {
    document.addEventListener('click', e => {
      if (panel.hidden) return;
      if (!panel.contains(e.target)) panel.hidden = true;
    });
  }
})();
const threadsEl = document.getElementById('threads');
const messagesEl = document.getElementById('messages');
const paneTitleEl = document.getElementById('paneTitle');
const statusEl = document.getElementById('status');
const crossBtnEl = document.getElementById('crossBtn');
let crossTarget = null;
const bodyEl = document.getElementById('body');
const composerEl = document.getElementById('composer');
const sendEl = document.getElementById('send');
const newBtnEl = document.getElementById('newBtn');
const toWrapEl = document.getElementById('toWrap');
const toFieldEl = document.getElementById('toField');
const suggestionsEl = document.getElementById('suggestions');
const simFieldEl = document.getElementById('simField');
const signalSetupEl = document.getElementById('signalSetup');
const signalSetupErrorEl = document.getElementById('signalSetupError');
const findBarEl = document.getElementById('findBar');
const findFieldEl = document.getElementById('findField');
const findCountEl = document.getElementById('findCount');
const findPrevEl = document.getElementById('findPrev');
const findNextEl = document.getElementById('findNext');
const findCloseEl = document.getElementById('findClose');
const searchFieldEl = document.getElementById('searchField');
const searchClearEl = document.getElementById('searchClear');
const attachEl = document.getElementById('attach');
const laterEl = document.getElementById('later');
const laterRowEl = document.getElementById('laterRow');
const laterAtEl = document.getElementById('laterAt');
const laterConfirmEl = document.getElementById('laterConfirm');
const laterCancelEl = document.getElementById('laterCancel');
const fileFieldEl = document.getElementById('fileField');
const attachmentsEl = document.getElementById('attachments');
const replyingEl = document.getElementById('replying');
const emojiBtnEl = document.getElementById('emojiBtn');
const emojiPanelEl = document.getElementById('emojiPanel');
const emojiTabsEl = document.getElementById('emojiTabs');
const emojiGridEl = document.getElementById('emojiGrid');

let activeThreadId = null;
/**
 * The other half of the pair, while a crossed-to conversation is open.
 *
 * One person is one row in the list now, so crossing to their other rail opens a thread
 * the list does not show -- and the row went un-highlighted, which read as nothing being
 * selected at all. The pair stays lit until a different conversation is chosen.
 */
let activePairId = null;
/** Find-within-the-conversation: the query, and which match is being looked at. */
let findQuery = '';
let findIndex = 0;
let findEls = [];
let activeThreadRail = 'sms'; // the open thread's rail; a SIM means nothing on Signal
let activeThreadTitle = '';
let composeMode = false;
// The number actually sent to. Set when a suggestion is picked, so the visible
// field can show a friendly name while we still send to the real address.
let chosenAddress = null;
let suggestions = [];
// The SIMs that can send. Empty on a one-SIM phone, which is most of them, and then
// nothing about the composer changes.
let sims = [];
let selIndex = -1;
let lookupTimer = null;
let lastThreads = [];
let lastMessagesSig = '';
let lastThreadsSig = '';
let filterQuery = '';
// Results from /api/search, which searches message bodies. Null means we are not searching
// and the list is the inbox. Filtering the fetched list, which is all this used to do, only
// ever matched a title or the single snippet a row carries.
let searchResults = null;
let searchSeq = 0;
// How many of the active thread's messages we're currently showing. Grows when the
// reader asks for older history.
let messageLimit = 300;
let hasMoreMessages = false;

function clearSuggestions() {
  suggestions = [];
  selIndex = -1;
  suggestionsEl.innerHTML = '';
}

function renderSuggestions() {
  suggestionsEl.innerHTML = '';
  suggestions.forEach((s, i) => {
    const row = document.createElement('div');
    row.className = 'suggestion' + (i === selIndex ? ' sel' : '');
    const n = document.createElement('div');
    n.className = 'sName';
    n.textContent = s.name || s.address;
    const a = document.createElement('div');
    a.className = 'sNum';
    a.textContent = s.address;
    row.append(n, a);
    row.addEventListener('mousedown', e => {
      e.preventDefault(); // keep focus so the composer stays usable
      pickSuggestion(i);
    });
    suggestionsEl.append(row);
  });
}

async function pickSuggestion(i) {
  const s = suggestions[i];
  if (!s) return;
  chosenAddress = s.address;
  toFieldEl.value = s.name ? s.name + ' <' + s.address + '>' : s.address;
  clearSuggestions();

  // If we've already got a conversation with this person, open it (with history)
  // rather than leaving them staring at an empty "New conversation" pane.
  try {
    const res = await api('/api/thread-for?address=' + encodeURIComponent(s.address));
    if (res.ok) {
      const info = await res.json();
      if (info.found && info.threadId) {
        await selectThread(info.threadId, info.title || s.name);
        bodyEl.focus();
        // If they are on Signal too, say so and offer it. Picking a contact here always
        // began an SMS, while the phone given the same contact offers the other rail --
        // and starting a Signal conversation was the one thing the browser could not do
        // at all, because Signal's directory already holds the thread and nothing here
        // pointed at it.
        offerSignalRail(info);
        return;
      }
      // No SMS history, but Signal may still know them. Signal's directory gives a thread
      // per contact, so it exists already -- it simply has no messages in it yet.
      if (info.signalThreadId) {
        await selectThread(info.signalThreadId, info.signalTitle || s.name);
        bodyEl.focus();
        return;
      }
    }
  } catch (e) {
    // Not fatal — fall through and let them compose a new thread
    console.warn('thread lookup failed', e);
  }
  bodyEl.focus();
}

/**
 * After opening someone's SMS thread from the composer, point out that they are on Signal
 * as well. The crossing badge does this for a thread reached from the list; reached from
 * the composer, loadCrossRail has already run for the same thread, so this only has to
 * make sure it is not missed -- the badge is in the header either way.
 */
function offerSignalRail(info) {
  if (!info.signalThreadId) return;
  statusEl.textContent = 'also on Signal — see the badge above';
  setTimeout(() => {
    if (statusEl.textContent === 'also on Signal — see the badge above') {
      statusEl.textContent = statusEl.classList.contains('live') ? 'live' : '';
    }
  }, 6000);
}

async function lookupContacts(q) {
  const res = await api('/api/contacts?q=' + encodeURIComponent(q));
  if (!res.ok) return;
  suggestions = await res.json().catch(() => []);
  selIndex = -1;
  renderSuggestions();
}

toFieldEl.addEventListener('input', () => {
  // Typing invalidates any previously picked contact
  chosenAddress = null;
  const q = toFieldEl.value.trim();
  clearTimeout(lookupTimer);
  if (q.length < 2) {
    clearSuggestions();
    return;
  }
  lookupTimer = setTimeout(() => lookupContacts(q), 180);
});

toFieldEl.addEventListener('keydown', e => {
  if (!suggestions.length) return;
  if (e.key === 'ArrowDown') {
    e.preventDefault();
    selIndex = (selIndex + 1) % suggestions.length;
    renderSuggestions();
  } else if (e.key === 'ArrowUp') {
    e.preventDefault();
    selIndex = (selIndex - 1 + suggestions.length) % suggestions.length;
    renderSuggestions();
  } else if (e.key === 'Enter') {
    if (selIndex >= 0) {
      e.preventDefault();
      pickSuggestion(selIndex);
    }
  } else if (e.key === 'Escape') {
    clearSuggestions();
  }
});

/** What to actually send to: the picked contact's number, else whatever was typed. */
function resolveRecipient() {
  if (chosenAddress) return chosenAddress;
  const raw = toFieldEl.value.trim();
  // Accept a pasted "Name <number>" form too
  const m = raw.match(/<([^>]+)>\s*$/);
  return m ? m[1].trim() : raw;
}

/* ── Per-conversation drafts ───────────────────────────────────────────────────
 * Unsent text belongs to the conversation it was typed in. Switching threads
 * stashes it against the thread being left and opens the new one with its own
 * draft (usually nothing, so a fresh box); coming back restores it.
 *
 * Held in memory only, by design — NOT localStorage. Closing or reloading the tab
 * discards drafts, which is the intended lifetime: this is message content, and it
 * has no business persisting in browser storage on a dashboard whose only gate is
 * a URL token. It also means no stale drafts pile up for threads long gone. */
const drafts = {};

/**
 * Save whatever is in the composer against the thread that's currently open.
 * Compose mode deliberately gets no draft slot: coming back to a "+" pane holding
 * old text with an empty recipient reads as a bug rather than a saved draft.
 */
function stashDraft() {
  if (composeMode || activeThreadId === null) return;
  const key = String(activeThreadId);
  const text = bodyEl.value;
  if (text.trim()) drafts[key] = text;
  else delete drafts[key]; // don't accumulate empties for every thread ever opened
  refreshDraftRow(activeThreadId);
}

function clearDraft(id) {
  delete drafts[String(id)];
  refreshDraftRow(id);
}

/**
 * Shared by the full render and the per-keystroke update, so both stay in step.
 * The italics alone mark a draft — no "Draft:" label; it just ate snippet width.
 */
function applySnippet(el, thread, draft) {
  el.className = draft ? 'snippet draft' : 'snippet';
  el.textContent = draft || (thread && thread.snippet) || '';
}

/**
 * Update one conversation's snippet in place. This runs on every keystroke, so it
 * deliberately does NOT call renderThreads() — that rebuilds all 300+ rows, which is
 * far too much work per character typed.
 */
function refreshDraftRow(id) {
  const row = threadsEl.querySelector('.thread[data-id="' + id + '"]');
  const snippet = row && row.querySelector('.snippet');
  if (!snippet) return; // filtered out of the list right now, or not rendered yet
  applySnippet(snippet, lastThreads.find(t => t.id === id), drafts[String(id)]);
}

/**
 * Size the composer to its content. The textarea starts at one row, so height has to
 * be reset before measuring or scrollHeight only ever ratchets upwards as text is
 * deleted. The CSS max-height caps it and takes over with a scrollbar past that.
 */
function autoGrow() {
  bodyEl.style.height = 'auto';
  bodyEl.style.height = bodyEl.scrollHeight + 'px';
}

// Keep the stashed draft current as they type, so switching away never loses a keystroke
bodyEl.addEventListener('input', () => {
  updateSendEnabled();
  stashDraft();
  autoGrow();
});

// Enter sends; Shift+Enter (and the other modifiers) fall through to the textarea's
// own newline. isComposing guards IME candidate selection, where Enter commits a word
// rather than ending the message.
bodyEl.addEventListener('keydown', e => {
  if (e.key !== 'Enter' || e.isComposing || e.keyCode === 229) return;
  if (e.shiftKey || e.altKey || e.ctrlKey || e.metaKey) return;
  e.preventDefault();
  if (!sendEl.disabled) composerEl.requestSubmit();
});

/*
 * Which SIM a new conversation goes out on.
 *
 * A reply never asks: it goes out on the SIM the conversation is already happening on, which
 * the phone works out for itself. It is only the first message of a new thread that has no
 * history to inherit from, and on a phone with two SIMs that is a real choice — without this
 * the browser could only ever start conversations on the default one.
 *
 * The phone sends an empty list when there is nothing to choose between, so this quietly does
 * nothing on the ordinary single-SIM phone.
 */
async function loadSims() {
  const data = await api('/api/sims').then(r => r.ok ? r.json() : null).catch(() => null);
  sims = (data && data.sims) || [];
  if (sims.length < 2) return;

  simFieldEl.innerHTML = '';
  sims.forEach(sim => {
    const option = document.createElement('option');
    option.value = String(sim.subId);
    option.textContent = simLabel(sim.subId);
    simFieldEl.append(option);
  });
}

/*
 * What to call a SIM.
 *
 * The carrier's own name for it, and the slot to tell two of the same carrier apart. Some
 * phones report no name at all, and then the slot is the whole label. One function so the
 * picker at the top and the marks down the thread always say the same words about the same
 * card; null for a subscription the phone no longer has, which is a SIM that has been taken
 * out since the message was sent and has no honest name left.
 */
function simLabel(subId) {
  const sim = sims.find(s => String(s.subId) === String(subId));
  if (!sim) return null;
  return sim.name ? sim.name + ' (SIM ' + sim.slot + ')' : 'SIM ' + sim.slot;
}

function enterComposeMode() {
  stashDraft(); // must run before composeMode/activeThreadId change out from under it
  composeMode = true;
  activeThreadId = null;
  activeThreadTitle = '';
  paneTitleEl.textContent = 'To:';
  toWrapEl.hidden = false;
  // Only when there is genuinely a choice; see loadSims.
  simFieldEl.hidden = sims.length < 2;
  // A new conversation always starts on SMS; there is no Signal compose path yet. Without
  // this the rail of the last thread opened would linger and gate the composer.
  activeThreadRail = 'sms';
  toFieldEl.value = '';
  chosenAddress = null;
  clearSuggestions();
  messagesEl.innerHTML = '<div id="empty">New conversation</div>';
  bodyEl.disabled = false;
  bodyEl.value = '';
  clearAttachments();
  autoGrow();
  toFieldEl.focus();
  // Drop the highlight from whatever thread was selected
  Array.from(threadsEl.children).forEach(el => el.classList.remove('active'));
}

function exitComposeMode() {
  composeMode = false;
  toWrapEl.hidden = true;
  simFieldEl.hidden = true;
  toFieldEl.value = '';
  chosenAddress = null;
  clearSuggestions();
}

newBtnEl.addEventListener('click', enterComposeMode);

// The clear button only exists while there is something to clear, so an empty box stays as
// plain as it was.
function syncSearchClearButton() {
  const hasQuery = searchFieldEl.value.length > 0;
  searchClearEl.hidden = !hasQuery;
  searchFieldEl.classList.toggle('has-query', hasQuery);
}

// Escape and the button do the same thing, through the same function - two copies of "clear
// the search" would eventually stop agreeing about what clearing means.
function clearSearch() {
  searchFieldEl.value = '';
  filterQuery = '';
  searchResults = null;
  searchSeq++;            // abandon anything still in flight
  syncSearchClearButton();
  renderThreads();
}

/**
 * Ask the phone to search, debounced. Two characters, matching the phone: one letter
 * matches most of an inbox and costs a full scan to say so.
 *
 * Every request carries a sequence number and a slower earlier one is discarded on arrival,
 * so typing quickly cannot leave the results of a prefix on screen.
 */
let searchTimer = null;
let searchAbort = null;
function runSearch() {
  const query = filterQuery.trim();
  // An earlier search that is still running is now worthless -- the reader has typed
  // past it. Dropping its result on arrival was not enough: each one scans every
  // conversation and copies the matches out of the database, so a fast typist could
  // leave half a dozen full scans running at once on a phone with one small CPU.
  if (searchAbort) searchAbort.abort();
  searchAbort = new AbortController();
  if (query.length < 2) {
    searchResults = null;
    renderThreads();
    return;
  }
  const seq = ++searchSeq;
  api('/api/search?q=' + encodeURIComponent(query), { signal: searchAbort.signal })
    .then(r => r.json())
    .then(d => {
      if (seq !== searchSeq) return;
      searchResults = d.results || [];
      renderThreads();
    })
    .catch(() => { /* leave the list alone; the status line already says if we are offline */ });
}

searchFieldEl.addEventListener('input', () => {
  filterQuery = searchFieldEl.value;
  syncSearchClearButton();
  // Redraw at once off what is already here, so typing feels immediate, and ask the phone
  // for the real answer a beat later.
  renderThreads();
  clearTimeout(searchTimer);
  searchTimer = setTimeout(runSearch, 200);
});

searchFieldEl.addEventListener('keydown', e => {
  if (e.key === 'Escape') {
    clearSearch();
  }
});

searchClearEl.addEventListener('click', () => {
  clearSearch();
  // Back to the box, so you can type a new search without reaching for the mouse again.
  searchFieldEl.focus();
});

/*
 * Pictures queued for the next send. They live here rather than in the file input because
 * the input can only hold what one pick put in it -- picking twice, or dropping a file onto
 * a thread that already has one queued, would silently replace the first.
 */
let pending = [];

/* A single MMS is small: the phone scales pictures down to the carrier's limit, but there is
 * no sense pushing a 40MB video over the tailnet only for the send to refuse it. */
const MAX_ATTACHMENT_BYTES = 25 * 1024 * 1024;

function addFiles(files) {
  let rejected = 0;
  Array.from(files || []).forEach(file => {
    if (file.size > MAX_ATTACHMENT_BYTES) { rejected++; return; }
    pending.push(file);
  });
  if (rejected) statusEl.textContent = rejected + ' file(s) too large';
  else clearSendFailure();
  renderAttachments();
}

function clearAttachments() {
  // Revoke first: each thumbnail holds an object URL, and dropping the list without
  // releasing them leaks the file's bytes for as long as the page stays open.
  Array.from(attachmentsEl.querySelectorAll('img')).forEach(img => URL.revokeObjectURL(img.src));
  pending = [];
  fileFieldEl.value = '';
  renderAttachments();
}

function renderAttachments() {
  Array.from(attachmentsEl.querySelectorAll('img')).forEach(img => URL.revokeObjectURL(img.src));
  attachmentsEl.innerHTML = '';
  attachmentsEl.hidden = pending.length === 0;

  pending.forEach((file, index) => {
    const thumb = document.createElement('div');
    thumb.className = 'thumb';

    if (file.type.startsWith('image/')) {
      const img = document.createElement('img');
      img.src = URL.createObjectURL(file);
      img.alt = file.name || 'attachment';
      thumb.appendChild(img);
    } else {
      const name = document.createElement('div');
      name.className = 'name';
      name.textContent = file.name || 'file';
      thumb.appendChild(name);
    }

    const remove = document.createElement('button');
    remove.type = 'button';
    remove.textContent = '\u00d7';
    remove.title = 'Remove';
    remove.addEventListener('click', () => {
      pending.splice(index, 1);
      renderAttachments();
    });
    thumb.appendChild(remove);

    attachmentsEl.appendChild(thumb);
  });

  updateSendEnabled();
}

/* A picture on its own is a message, so Send has to come alive for an empty box too. */
function updateSendEnabled() {
  const canSend = !bodyEl.disabled && (bodyEl.value.trim() !== '' || pending.length > 0);
  sendEl.disabled = !canSend;
  attachEl.disabled = bodyEl.disabled;
  emojiBtnEl.disabled = bodyEl.disabled;
  // A scheduled message is text only, on both rails: an attachment would have to be kept
  // somewhere until the alarm fires, and cleaned up if the message is cancelled, which is
  // a queue with an owner rather than a field on a row.
  laterEl.disabled = bodyEl.disabled || bodyEl.value.trim() === '' || pending.length > 0
    || composeMode || activeThreadId === null;
  if (laterEl.disabled && !laterRowEl.hidden) hideLater();
}

/* ── Send later ────────────────────────────────────────────────────────────────
 * The phone holds the message and its own alarm sends it, which is the same thing
 * that happens when one is scheduled on the phone -- so it still goes out if this
 * browser is closed, and it appears in the phone's scheduled list either way. */

function hideLater() {
  laterRowEl.hidden = true;
}

laterEl.addEventListener('click', () => {
  if (laterRowEl.hidden) {
    // Default to an hour out, rounded to the next five minutes: a sensible starting
    // point that is never in the past by the time anyone reads it.
    const at = new Date(nowMs() + 3600 * 1000);
    at.setMinutes(Math.ceil(at.getMinutes() / 5) * 5, 0, 0);
    laterAtEl.value = localDatetimeValue(at);
    laterRowEl.hidden = false;
    laterAtEl.focus();
  } else {
    hideLater();
  }
});

laterCancelEl.addEventListener('click', hideLater);

/** What <input type="datetime-local"> wants: local wall-clock, no zone, no seconds. */
function localDatetimeValue(d) {
  const pad = n => String(n).padStart(2, '0');
  return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) +
    'T' + pad(d.getHours()) + ':' + pad(d.getMinutes());
}

function nowMs() {
  return new Date().getTime();
}

laterConfirmEl.addEventListener('click', async () => {
  const text = bodyEl.value.trim();
  if (!text || activeThreadId === null) return;
  const at = new Date(laterAtEl.value).getTime();
  if (!at || Number.isNaN(at)) { statusEl.textContent = 'pick a time'; return; }
  if (at <= nowMs()) { statusEl.textContent = 'that time has gone'; return; }

  // The phone's clock decides, not this browser's -- they can differ, and the alarm is
  // the phone's. Sent as wall-clock milliseconds, which is what both agree on.
  const sentThreadId = activeThreadId;
  laterConfirmEl.disabled = true;
  const res = await api('/api/threads/' + sentThreadId + '/send', Object.assign(
    { method: 'POST' },
    sendRequestBody({ body: text, at: String(at) })
  ));
  laterConfirmEl.disabled = false;
  if (!res.ok) { await reportSendFailure(res); return; }
  clearSendFailure();
  clearDraft(sentThreadId);
  if (activeThreadId === sentThreadId) bodyEl.value = '';
  autoGrow();
  hideLater();
  updateSendEnabled();
  statusEl.textContent = 'scheduled';
});

attachEl.addEventListener('click', () => fileFieldEl.click());
fileFieldEl.addEventListener('change', () => addFiles(fileFieldEl.files));

/* Paste a screenshot straight into the composer -- the fastest path from a screen grab to a
 * text, and the one case where a filename is often missing entirely. */
bodyEl.addEventListener('paste', e => {
  const files = Array.from(e.clipboardData ? e.clipboardData.files : []);
  if (files.length) {
    e.preventDefault();
    addFiles(files);
  }
});

/* Drag and drop over the conversation pane. dragover must be cancelled or the browser
 * navigates to the file instead of handing it over. */
['dragenter', 'dragover'].forEach(name => {
  messagesEl.addEventListener(name, e => {
    if (bodyEl.disabled) return;
    e.preventDefault();
    messagesEl.classList.add('dropping');
  });
});
['dragleave', 'drop'].forEach(name => {
  messagesEl.addEventListener(name, () => messagesEl.classList.remove('dropping'));
});
messagesEl.addEventListener('drop', e => {
  if (bodyEl.disabled) return;
  e.preventDefault();
  addFiles(e.dataTransfer && e.dataTransfer.files);
});

/*
 * Build the request for a send. With nothing attached this stays the JSON the relay has
 * always taken; with a file it becomes multipart, because base64 in a JSON body would inflate
 * the bytes by a third for no gain. Field names match what the relay looks for: attachment0,
 * attachment1, and so on.
 */
/*
 * Say what actually went wrong. The relay refuses a send whose picture it cannot read, and
 * "send failed" on its own would leave someone retrying the same unreadable file forever.
 * The composer keeps its text and its queue either way, so a retry is one click.
 */
/*
 * A send the phone refused because the recipient's safety number changed.
 *
 * The phone answers 409 with the conversation and who it is, rather than a sentence, because
 * this is a decision and not an error: a changed key is what a reinstall or a new phone
 * produces, and it is also what interception looks like. Only the person can tell those apart,
 * so they are asked -- and until this existed the browser simply reported the sentence, which
 * left the conversation unsendable from here with no remedy anywhere on the page.
 *
 * Returns true when the caller should try the same send again.
 *
 * ⚠ The response body is read ONLY on 409. A Response can be read once, and every other status
 * is passed back unread so reportSendFailure can still get the message out of it.
 */
async function acceptedChangedSafetyNumber(res) {
  if (res.status !== 409) return false;
  const payload = await res.json().catch(() => null);
  const info = payload && payload.safetyNumber;
  if (!info || !info.threadKey) {
    statusEl.textContent = (payload && payload.error) || 'send failed';
    return false;
  }

  const who = info.name || 'them';
  const ok = confirm(
    'The safety number for ' + who + ' has changed.\n\n' +
    'That usually means they reinstalled Signal or got a new phone. It can also mean somebody ' +
    'is intercepting the conversation. If you are not sure, check with them another way before ' +
    'sending.\n\n' +
    'Send anyway?'
  );
  if (!ok) {
    // Said plainly, because nothing was sent and the composer still holds the message.
    statusEl.textContent = 'not sent — safety number not accepted';
    return false;
  }

  const accepted = await api('/api/signal/accept-identity', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ threadKey: info.threadKey })
  });
  if (!accepted.ok) {
    // ⚠ The phone answers false when nothing was accepted, precisely so this cannot report
    // success wrongly. Retrying here would walk straight back into the same refusal and look
    // like the button did nothing.
    await reportSendFailure(accepted);
    return false;
  }
  return true;
}

async function reportSendFailure(res) {
  const detail = await res.json().then(j => j && j.error).catch(() => null);
  statusEl.textContent = detail || 'send failed';
}

/*
 * Put the status line back to what the connection is actually doing. Without this a refusal
 * stays on screen after the next send succeeds -- and "could not be read as a picture" sitting
 * above a message that plainly went is worse than no message at all.
 */
function clearSendFailure() {
  statusEl.textContent = statusEl.classList.contains('live') ? 'live' : 'reconnecting…';
}

/*
 * Links in a message body, made clickable.
 *
 * Built out of text nodes and anchor elements, never innerHTML. Message bodies are the one
 * thing on this page written by someone else, and the moment they are parsed as markup a
 * text someone sends you can run script here. So the text is split, and only the parts that
 * matched a URL become links -- everything else stays a text node and cannot be anything else.
 *
 * The scheme is checked too. A body reading `javascript:alert(1)` matches nothing below, but
 * the check is on the href rather than on the pattern so that widening the pattern later
 * cannot quietly widen what is allowed to be an href.
 */
const LINK_PATTERN = /\b((?:https?:\/\/|www\.)[^\s<>"']+|[^\s<>"'@]+@[^\s<>"'@.]+\.[^\s<>"'@]+)/gi;

function safeHref(raw) {
  const candidate = /^www\./i.test(raw) ? 'https://' + raw
    : raw.includes('@') && !/^[a-z][a-z0-9+.-]*:/i.test(raw) ? 'mailto:' + raw
    : raw;
  try {
    const u = new URL(candidate);
    return (u.protocol === 'http:' || u.protocol === 'https:' || u.protocol === 'mailto:')
      ? u.href : null;
  } catch (e) {
    return null;
  }
}

/*
 * A message's text with its styles, as the phone draws it: bold, italic, strikethrough,
 * monospace, and spoilers hidden until clicked. Styles arrive as [start, length, code] against
 * the untrimmed body, and the text is drawn trimmed, so every range is moved by what the trim
 * took off the front. Links are found within each styled stretch.
 */
function appendStyled(parent, raw, styles) {
  const lead = raw.length - raw.trimStart().length;
  const text = raw.trim();
  const ranges = (styles || [])
    .map(r => ({ s: Math.max(0, r[0] - lead), e: Math.min(text.length, r[0] + r[1] - lead), st: r[2] }))
    .filter(r => r.e > r.s);
  if (!ranges.length) { appendLinkified(parent, text); return; }
  const cuts = new Set([0, text.length]);
  ranges.forEach(r => { cuts.add(r.s); cuts.add(r.e); });
  const points = [...cuts].sort((a, b) => a - b);
  for (let i = 0; i < points.length - 1; i++) {
    const a = points[i], b = points[i + 1];
    const on = new Set(ranges.filter(r => r.s <= a && r.e >= b).map(r => r.st));
    let host = parent;
    const wrap = (tag, cls) => {
      const el = document.createElement(tag);
      if (cls) el.className = cls;
      host.appendChild(el);
      host = el;
    };
    if (on.has('b')) wrap('b');
    if (on.has('i')) wrap('i');
    if (on.has('t')) wrap('s');
    if (on.has('m')) wrap('code');
    if (on.has('s')) {
      wrap('span', 'spoiler');
      host.title = 'Spoiler: click to show';
      host.addEventListener('click', e => e.currentTarget.classList.add('shown'), { once: true });
    }
    appendLinkified(host, text.slice(a, b));
  }
}

function appendLinkified(parent, text) {
  let last = 0;
  text.replace(LINK_PATTERN, (match, _g, offset) => {
    // Trailing punctuation is far more often the sentence's than the URL's.
    let url = match;
    const trailing = url.match(/[.,;:!?)\]]+$/);
    if (trailing) url = url.slice(0, -trailing[0].length);

    const href = safeHref(url);
    if (!href) return match;

    if (offset > last) parent.appendChild(document.createTextNode(text.slice(last, offset)));
    const a = document.createElement('a');
    a.href = href;
    a.textContent = url;          // shown as written, not as resolved
    a.target = '_blank';
    a.rel = 'noopener noreferrer';
    a.className = 'msgLink';
    parent.appendChild(a);
    last = offset + url.length;
    return match;
  });
  if (last < text.length) parent.appendChild(document.createTextNode(text.slice(last)));
}

function sendRequestBody(fields) {
  if (pending.length === 0) {
    return {
      // The charset is not decoration. NanoHTTPD decodes a request body with the charset
      // named in this header and falls back to US-ASCII when there is none -- which turns
      // every emoji, accent and curly quote into replacement characters, unrecoverably,
      // before the message is ever sent.
      headers: { 'Content-Type': 'application/json; charset=utf-8' },
      body: JSON.stringify(fields)
    };
  }

  const form = new FormData();
  // Multipart cannot be fixed the same way: the browser writes the Content-Type itself
  // (it has to -- the boundary is its own), so the request carries no charset and the text
  // fields would be read as US-ASCII. Base64 is pure ASCII and survives that untouched.
  Object.keys(fields).forEach(key => form.append(key + 'B64', toBase64Utf8(fields[key])));
  pending.forEach((file, index) => {
    form.append('attachment' + index, file, file.name || ('attachment' + index));
  });
  // No Content-Type header, so the browser sets it along with the boundary it generated.
  return { body: form };
}

/*
 * The emoji picker. The catalogue is Unicode's own, already narrowed at build time to the
 * codepoints the Kompakt's font can actually draw as a single glyph -- so nothing offered here
 * can arrive on the phone as an empty box. Skin tones and the family sequences are left out for
 * the same reason: this font has no ligatures for them, and they would come apart into pieces.
 */
let emojiLoaded = false;

async function loadEmoji() {
  if (emojiLoaded) return;
  const categories = await api('/emoji.json').then(r => r.json()).catch(() => null);
  if (!categories) return;
  emojiLoaded = true;

  categories.forEach((category, index) => {
    const tab = document.createElement('button');
    tab.type = 'button';
    tab.textContent = category.name;
    tab.addEventListener('click', () => {
      Array.from(emojiTabsEl.children).forEach(b => b.classList.remove('on'));
      tab.classList.add('on');
      showEmoji(category.emoji);
    });
    emojiTabsEl.appendChild(tab);
    if (index === 0) { tab.classList.add('on'); showEmoji(category.emoji); }
  });
}

function showEmoji(list) {
  emojiGridEl.innerHTML = '';
  const frag = document.createDocumentFragment();
  list.forEach(glyph => {
    const b = document.createElement('button');
    b.type = 'button';
    b.textContent = glyph;
    b.addEventListener('click', () => insertAtCursor(glyph));
    frag.appendChild(b);
  });
  emojiGridEl.appendChild(frag);
  emojiGridEl.scrollTop = 0;
}

/* Insert where the caret is, not at the end -- an emoji usually belongs mid-sentence, and
 * appending would make the picker useless for anything but the last character. */
function insertAtCursor(text) {
  const start = bodyEl.selectionStart, end = bodyEl.selectionEnd;
  bodyEl.value = bodyEl.value.slice(0, start) + text + bodyEl.value.slice(end);
  const caret = start + text.length;
  bodyEl.setSelectionRange(caret, caret);
  bodyEl.focus();
  autoGrow();
  updateSendEnabled();
  stashDraft();
}

function toggleEmojiPanel(open) {
  const show = open === undefined ? !emojiPanelEl.classList.contains('open') : open;
  emojiPanelEl.classList.toggle('open', show);
  if (show) loadEmoji();
}

emojiBtnEl.addEventListener('click', () => toggleEmojiPanel());
document.addEventListener('keydown', e => {
  if (e.key === 'Escape' && emojiPanelEl.classList.contains('open')) toggleEmojiPanel(false);
});

/** UTF-8 bytes of a string, base64'd. btoa alone throws on anything above U+00FF. */
function toBase64Utf8(text) {
  const bytes = new TextEncoder().encode(text == null ? '' : String(text));
  let binary = '';
  bytes.forEach(b => { binary += String.fromCharCode(b); });
  return btoa(binary);
}

function api(path, options) {
  const opts = options || {};
  // The header says the request comes from this page's own script; the phone refuses a
  // change without it, so another page cannot make one.
  opts.headers = Object.assign({ 'Authorization': 'Bearer ' + token, 'X-Kotozute': '1' }, opts.headers || {});
  return fetch(path, opts).then(res => {
    // A stored token stops working when this browser is forgotten on the phone (or goes 30
    // days unused). Without this the browser holds a token that will never be accepted again
    // and every request 401s for ever, with no prompt, because the code gate only appears
    // when there is NO token at all.
    if (res.status === 401 && token) {
      try { localStorage.removeItem(STORED_TOKEN_KEY); } catch { /* nothing to clear */ }
      token = '';
      showPairCodePrompt('This browser is no longer paired with the phone. ' +
        'Open Settings &rarr; Desktop Sync &rarr; Show link and enter the code.');
    }
    return res;
  });
}

/**
 * How long a disappearing message has left, in the coarsest unit that is still true.
 * "in 3 days" is more use than a count of hours, and a message already past its deadline
 * is shown as going rather than as gone -- the sweep that removes it runs on its own
 * schedule, and claiming it is gone while it is on screen would be the wrong kind of true.
 */
function expiryLabel(at) {
  const left = at - Date.now();
  if (left <= 0) return 'expiring';
  const mins = Math.round(left / 60000);
  if (mins < 60) return 'in ' + Math.max(1, mins) + 'm';
  const hours = Math.round(mins / 60);
  if (hours < 48) return 'in ' + hours + 'h';
  return 'in ' + Math.round(hours / 24) + 'd';
}

// The list row has room for a date or a time, so a day other than today is just its date. A
// message's own stamp keeps the time on every day: a thread read back from last week is
// still a conversation with gaps in it, and the date alone flattens a morning and an evening
// into one line. The year comes in only when it is not this one.
function formatTime(ms, withTime) {
  if (!ms) return '';
  const d = new Date(ms);
  const now = new Date();
  const time = d.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  if (d.toDateString() === now.toDateString()) return time;
  const date = d.toLocaleDateString([], d.getFullYear() === now.getFullYear()
    ? { month: 'short', day: 'numeric' }
    : { month: 'short', day: 'numeric', year: 'numeric' });
  return withTime ? date + ', ' + time : date;
}

// Which shelf the list is showing. The archive is a place things go into from the row
// menu, so there has to be a way to look at it -- otherwise archiving in the browser means
// the conversation leaves and can only be found again on the phone.
let showingArchived = false;

/*
 * The last body of each polled route, kept as text with its ETag. The phone answers 304 with
 * nothing when it has not changed, which is almost every poll; resending the whole list and
 * the whole open conversation every five seconds came to about 900 MB in one day. Kept as text
 * and parsed afresh, so nothing done to a parsed copy can leak into the next poll's answer.
 */
const pollCache = new Map();

/** GET [path] as parsed JSON, or null on failure; [res] is still handed back for the status. */
async function getPolled(path) {
  const held = pollCache.get(path);
  const res = await api(path, held ? { headers: { 'If-None-Match': held.etag } } : {});
  if (res.status === 304 && held) return { res, data: JSON.parse(held.text) };
  if (!res.ok) return { res, data: null };
  const text = await res.text();
  const etag = res.headers.get('ETag');
  if (etag) {
    pollCache.delete(path);
    pollCache.set(path, { etag, text });
    // One entry per conversation visited; the oldest go first.
    while (pollCache.size > 20) pollCache.delete(pollCache.keys().next().value);
  }
  return { res, data: JSON.parse(text) };
}

async function loadThreads() {
  const { res, data: threads } = await getPolled('/api/threads' + (showingArchived ? '?archived=1' : ''));
  if (!threads) {
    statusEl.textContent = res.status === 401 ? 'bad token' : 'error';
    statusEl.classList.remove('live');
    return;
  }
  lastThreads = threads;

  // Same reasoning as loadMessages: don't rebuild the list (and lose its scroll
  // position) on every poll tick when nothing changed. The filter text is part of
  // the signature so typing in the search box re-renders immediately.
  const sig = threads.map(t => t.id + ':' + t.date + ':' + (t.unread ? 'u' : 'r')).join('|') +
    '#' + activeThreadId + '#' + activePairId + '#' + filterQuery + '#' + showingArchived;
  if (sig === lastThreadsSig) return;
  lastThreadsSig = sig;
  renderThreads();
}

/** Draw the (optionally filtered) conversation list from whatever we last fetched. */
function renderThreads() {
  const prevScroll = threadsEl.scrollTop;
  const q = filterQuery.trim().toLowerCase();
  // Server results when we have them, otherwise the local filter -- which is what shows
  // between a keystroke and the phone answering, and when the query is too short to send.
  const threads = !q ? lastThreads
    : (searchResults !== null ? searchResults : lastThreads.filter(t =>
        (t.title || '').toLowerCase().includes(q) || (t.snippet || '').toLowerCase().includes(q)));

  // Shown only when it has something to do, the same rule the phone applies to the same
  // item -- and judged on the whole inbox, not the filtered view, or searching would hide
  // a button whose job is the inbox.
  markAllBtn.hidden = showingArchived || !lastThreads.some(t => t.unread);

  threadsEl.innerHTML = '';
  if (!threads.length) {
    const none = document.createElement('div');
    none.id = 'noMatches';
    none.textContent = q ? 'No conversations match “' + filterQuery.trim() + '”' : 'No conversations yet';
    threadsEl.append(none);
    return;
  }
  threads.forEach(t => {
    const div = document.createElement('div');
    const isActive = t.id === activeThreadId || (activePairId !== null && t.id === activePairId);
    div.className = 'thread' + (t.unread ? ' unread' : '') + (isActive ? ' active' : '');
    const row = document.createElement('div');
    row.className = 'row';
    const name = document.createElement('span');
    name.className = 'name';
    name.textContent = t.title || '(no name)';
    const when = document.createElement('span');
    when.className = 'when';
    when.textContent = formatTime(t.date);
    row.append(name);
    // Which rail the thread rides. Only Signal is marked: unmarked means SMS, which keeps
    // the badge off nearly every row in a list that is mostly SMS.
    if (t.rail === 'signal') {
      const rail = document.createElement('span');
      rail.className = 'rail';
      rail.textContent = 'Signal';
      row.append(rail);
    }
    row.append(when);
    const snippet = document.createElement('div');
    if (t.matches > 0) {
      // A hit inside a conversation, not the conversation's last line.
      snippet.className = 'snippet';
      snippet.textContent = t.matches + (t.matches === 1 ? ' message' : ' messages');
    } else {
      applySnippet(snippet, t, drafts[String(t.id)]);
    }
    div.dataset.id = t.id; // lets a keystroke update just this row, see refreshDraftRow
    div.append(row, snippet);
    // A hit inside a conversation opens it already looking for what was searched, so the
    // reader lands on the match rather than at the bottom of a thread they have to re-read.
    // openId, where the phone says so, is the rail this row is reporting -- a row named
    // after a text should not open the Signal side and show neither that message nor any
    // reason it was named after it. The pair still lights up either way.
    div.addEventListener('click', () =>
        selectThread(t.openId ?? t.id, t.title, t.matches > 0 ? filterQuery.trim() : '',
            t.openId != null ? t.id : undefined));
    // The phone opens this set with a long press; on a keyboard and mouse it is the
    // right-click, and on a touchscreen the long press still arrives as one.
    div.addEventListener('contextmenu', e => {
      e.preventDefault();
      openThreadMenu(t, e.clientX, e.clientY);
    });
    threadsEl.append(div);
  });
  threadsEl.scrollTop = prevScroll;
}

const threadMenuEl = document.getElementById('threadMenu');
const markAllBtn = document.getElementById('markAllBtn');

/**
 * Everything the phone offers on a conversation. The rails do not offer the same set --
 * Signal has mute and no delete here, SMS has delete and no mute -- so the menu is built
 * per row from what that rail can actually do, rather than showing an item that answers
 * with an error.
 */
function openThreadMenu(t, x, y) {
  const signal = t.rail === 'signal';
  const items = [];
  // Only Signal has safety numbers; SMS has no such idea, so the item is not offered
  // there rather than offered and refused.
  if (signal) items.push(['Safety number\u2026', '@info']);
  items.push(
    ['Mark unread', 'unread'],
    [t.pinned ? 'Unpin' : 'Pin', t.pinned ? 'unpin' : 'pin'],
  );
  // Both rails now. On Signal it is the thread's own mute flag; on SMS it is that
  // conversation's notification preference, which is the same thing said differently.
  items.push([t.muted ? 'Unmute' : 'Mute', t.muted ? 'unmute' : 'mute']);
  items.push([t.archived ? 'Move to inbox' : 'Archive', t.archived ? 'unarchive' : 'archive']);
  items.push(null);
  // SMS keeps a blocked flag on the row, so it can be a toggle. Signal's block lives on
  // the account rather than here, and the row cannot say which way round it is, so that
  // rail is offered the action and not a claim about its current state.
  if (signal) items.push(['Block', 'block', true]);
  else items.push([t.blocked ? 'Unblock' : 'Block', t.blocked ? 'unblock' : 'block', true]);
  // Deleting a Signal conversation here would clear only this device's copy while the
  // bridge kept its own, which reads as "it came back" the next time anything syncs. Not
  // offered rather than offered and surprising.
  if (!signal) items.push(['Delete', 'delete', true]);

  threadMenuEl.innerHTML = '';
  items.forEach(item => {
    if (!item) { threadMenuEl.append(document.createElement('hr')); return; }
    const [label, action, danger] = item;
    const b = document.createElement('button');
    b.type = 'button';
    b.textContent = label;
    if (danger) b.className = 'danger';
    b.addEventListener('click', () => runThreadAction(t, action, label));
    threadMenuEl.append(b);
  });

  threadMenuEl.hidden = false;
  // Placed after unhiding, so the measurement is of something with a size. Kept on screen
  // at the bottom and right edges, where a menu opened on the last row would otherwise
  // hang off the window.
  const r = threadMenuEl.getBoundingClientRect();
  const left = Math.min(x, window.innerWidth - r.width - 8);
  const top = Math.min(y, window.innerHeight - r.height - 8);
  threadMenuEl.style.left = Math.max(8, left) + 'px';
  threadMenuEl.style.top = Math.max(8, top) + 'px';
}

/**
 * What can be done with one message.
 *
 * Copy and forward work on either rail; delete is SMS only. That is not an omission --
 * there is no delete for a Signal message anywhere in this app, the phone's own thread
 * screen included, and the id the browser holds for one is a derived number rather than
 * the real one, so there would be nothing to address.
 */
const REACTIONS = ['\u2764\ufe0f', '\uD83D\uDC4D', '\uD83D\uDC4E', '\uD83D\uDE02', '\uD83D\uDE2E', '\uD83D\uDE22'];

/*
 * The six an SMS reaction offers: the iPhone's own tapbacks, which have fixed phrases
 * ("Loved", "Laughed at") that iPhones and Google Messages both read back as a reaction.
 * The same list as EmojiReactionRepository.SMS_CHOICES on the phone.
 */
const SMS_REACTIONS = ['\u2764\ufe0f', '\uD83D\uDC4D', '\uD83D\uDC4E', '\uD83D\uDE02', '\u203c\ufe0f', '\u2753'];

/*
 * A reply to one Signal message. Held against the thread it was started in, so switching
 * conversations cannot send it as a quote into the wrong one; kept until the send goes, so a
 * send refused over a changed safety number and retried still goes as a reply.
 */
let replyTo = null;

function startReply(m) {
  const who = m.isMe ? 'You' : (m.from || paneTitleEl.textContent || '');
  const what = (m.body || '').replace(/\s+/g, ' ').trim() || '(a picture)';
  replyTo = { threadId: activeThreadId, date: m.date };
  replyingEl.textContent = 'Replying to ' + who + ': ' + what + ' \u2014 click to cancel';
  replyingEl.hidden = false;
  bodyEl.focus();
}

function clearReply() {
  replyTo = null;
  replyingEl.hidden = true;
  replyingEl.textContent = '';
}

replyingEl.addEventListener('click', clearReply);

/** The quote field for a send from [threadId], or nothing when it is not a reply there. */
function replyFields(threadId) {
  return replyTo && replyTo.threadId === threadId ? { quoteTs: String(replyTo.date) } : {};
}

/**
 * The text highlighted inside [el], or '' when nothing is or the highlight reaches outside it.
 * Read when the menu opens: the click on a menu item can clear the selection before it runs.
 */
function selectionWithin(el) {
  const sel = window.getSelection();
  if (!sel || sel.isCollapsed || sel.rangeCount === 0) return '';
  const range = sel.getRangeAt(0);
  if (!el.contains(range.startContainer) || !el.contains(range.endContainer)) return '';
  return sel.toString();
}

function openMessageMenu(m, x, y, selected) {
  const text = (m.body || '').trim();
  const items = [];
  // On Signal, by Signal's own id, not the numeric one the list keys on -- that one is a
  // hash of it and the phone cannot turn it back into a row. On SMS, by the row's id: the
  // reaction quotes the text ("Loved “…”"), or names the picture when there is none
  // ("Loved an image").
  const isSignal = activeThreadRail === 'signal';
  const canReact = isSignal ? !!m.signalId : !!text || (m.attachments || []).length > 0;
  const mine = ((m.reactions || []).find(r => r.mine) || {}).emoji || '';
  if (isSignal && canReact) items.push(['Reply', () => startReply(m)]);
  // A highlight is what the person meant to copy; the whole message stays one item below.
  if (selected && selected.trim()) items.push(['Copy selection', () => copyText(selected)]);
  if (text) items.push(['Copy text', () => copyText(text)]);
  // A picture is half of what some messages say; forwarding only the words dropped it.
  const files = (m.attachments || []).filter(att => att.url);
  if (text || files.length) items.push(['Forward\u2026', () => forwardMessage(text, files)]);
  // The thread's rail, not the message's: an SMS message carries no rail field at all, so
  // testing the message would rely on an absence rather than a fact.
  if (text && activeThreadRail !== 'signal') {
    items.push(null);
    items.push(['Delete', () => deleteMessage(m), true]);
  }
  if (canReact && mine) items.push(['Remove my ' + mine, () => react(m, mine, true)]);
  // Taking a Signal message back, for everyone it reached. The phone decides whether this is
  // still possible -- it is ours-only and inside a window -- and sends the answer with the
  // message, so this menu and the phone's cannot offer different things about the same row.
  if (activeThreadRail === 'signal' && m.signalId && m.canWithdraw) {
    items.push(null);
    items.push(['Take back for everyone', () => withdrawMessage(m), true]);
  }
  if (!items.length && !canReact) return;

  threadMenuEl.innerHTML = '';

  // The emoji sit in a row at the top of the menu rather than as six more list items:
  // picking a reaction is one glance and one click, and a stack of labelled rows would
  // make it read like six separate commands.
  if (canReact) {
    const row = document.createElement('div');
    row.className = 'reactRow';
    (isSignal ? REACTIONS : SMS_REACTIONS).forEach(emoji => {
      const b = document.createElement('button');
      b.type = 'button';
      b.textContent = emoji;
      // Clicking the one already given takes it back, which is what tapping it again
      // does in Signal itself.
      if (emoji === mine) b.className = 'on';
      b.addEventListener('click', () => {
        closeThreadMenu();
        react(m, emoji, emoji === mine);
      });
      row.append(b);
    });
    threadMenuEl.append(row);
    if (items.length) threadMenuEl.append(document.createElement('hr'));
  }

  items.forEach(item => {
    if (!item) { threadMenuEl.append(document.createElement('hr')); return; }
    const [label, run, danger] = item;
    const b = document.createElement('button');
    b.type = 'button';
    b.textContent = label;
    if (danger) b.className = 'danger';
    b.addEventListener('click', () => { closeThreadMenu(); run(); });
    threadMenuEl.append(b);
  });

  threadMenuEl.hidden = false;
  const r = threadMenuEl.getBoundingClientRect();
  threadMenuEl.style.left = Math.max(8, Math.min(x, window.innerWidth - r.width - 8)) + 'px';
  threadMenuEl.style.top = Math.max(8, Math.min(y, window.innerHeight - r.height - 8)) + 'px';
}

/**
 * Ask the phone to put an emoji on a message, or take ours back off. On SMS the phone sends
 * a text of its own ("Loved “…”"), which the other phone reads as a reaction.
 *
 * Nothing is drawn optimistically. The reaction is only real once the phone has it -- on
 * Signal, once Signal has echoed it back -- and a chip that appeared instantly and then
 * vanished would be worse than one that took a second to arrive.
 */
async function react(m, emoji, remove) {
  try {
    // api() resolves with the response whatever the status, so a refusal has to be read
    // off it rather than caught.
    const res = activeThreadRail === 'signal'
      ? await api('/api/signal/react', {
        method: 'POST',
        body: JSON.stringify({ id: m.signalId, emoji: emoji, remove: !!remove }),
      })
      : await api('/api/react', {
        method: 'POST',
        body: JSON.stringify({ id: m.id, emoji: emoji, remove: !!remove }),
      });
    if (!res.ok) { statusEl.textContent = 'could not react'; return; }
    statusEl.textContent = remove ? 'reaction removed' : 'reacted';
    lastMessagesSig = ''; // let the next poll redraw rather than waiting for a new message
  } catch (e) {
    statusEl.textContent = 'could not react';
  }
}

/*
 * Ask the phone to take one of our own Signal messages back, for everyone it reached.
 *
 * ⚠ Confirmed first and not undoable, like the SMS delete beside it -- but it is a different
 * act and says so: deleting an SMS removes it from this phone, while this reaches into
 * everybody else's copy of the conversation.
 *
 * Nothing is drawn optimistically. The phone rewrites the row when Signal has accepted the
 * withdrawal, and a bubble that vanished here and came back would be worse than one that took
 * a moment to go.
 */
async function withdrawMessage(m) {
  if (!confirm('Take this message back for everyone? It will be removed from their ' +
               'conversation too. This cannot be undone.')) return;
  try {
    const res = await api('/api/signal/withdraw', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ messageId: m.signalId }),
    });
    if (!res.ok) {
      const detail = await res.json().then(j => j && j.error).catch(() => null);
      statusEl.textContent = detail || 'could not take it back';
      return;
    }
    statusEl.textContent = 'taken back';
    lastMessagesSig = ''; // let the next poll redraw it
    await loadMessages();
  } catch (e) {
    statusEl.textContent = 'could not take it back';
  }
}

async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text);
    statusEl.textContent = 'copied';
  } catch (e) {
    // Clipboard access needs a secure context, and this is served over plain HTTP on a
    // tailnet. Fall back to the old selection trick rather than failing silently.
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.append(ta);
    ta.select();
    try { document.execCommand('copy'); statusEl.textContent = 'copied'; }
    catch (e2) { statusEl.textContent = 'could not copy'; }
    ta.remove();
  }
}

/**
 * Forwarding is composing a new message that already says the thing, pictures and all. Each
 * attachment is fetched back from the phone the way the bubble drew it (the session cookie
 * proves it) and queued like a file picked by hand, so the send path is the ordinary one.
 */
async function forwardMessage(text, files) {
  enterComposeMode();
  bodyEl.value = text;
  autoGrow();
  bodyEl.focus();
  if (!files.length) return;
  statusEl.textContent = 'fetching the attachment\u2026';
  const fetched = [];
  let missed = 0;
  for (const [i, att] of files.entries()) {
    try {
      const res = await fetch(att.url, { credentials: 'same-origin' });
      if (!res.ok) { missed++; continue; }
      const blob = await res.blob();
      const type = blob.type || att.type || 'application/octet-stream';
      // The label is a file name for some parts and only the type ("image/jpeg") for others.
      const label = att.label || '';
      const name = /^[^/]+\.[A-Za-z0-9]{2,5}$/.test(label) ? label : ('attachment' + i + extensionFor(type));
      fetched.push(new File([blob], name, { type: type }));
    } catch (e) {
      missed++;
    }
  }
  // The person may have moved on to another thread while the bytes came in.
  if (!composeMode) return;
  statusEl.textContent = '';
  addFiles(fetched);
  if (missed) statusEl.textContent = 'could not fetch ' + missed + ' attachment(s)';
}

function extensionFor(type) {
  const ext = { 'image/jpeg': '.jpg', 'image/png': '.png', 'image/gif': '.gif', 'image/webp': '.webp',
    'video/mp4': '.mp4', 'audio/mpeg': '.mp3', 'audio/mp4': '.m4a', 'audio/amr': '.amr' }[type];
  return ext || '';
}

async function deleteMessage(m) {
  if (!confirm('Delete this message? This cannot be undone.')) return;
  try {
    const res = await api('/api/messages/' + m.id + '/delete', { method: 'POST' });
    if (!res.ok) {
      const d = await res.json().catch(() => ({}));
      statusEl.textContent = d.error || 'could not delete that';
      return;
    }
    lastMessagesSig = '';
    await loadMessages();
  } catch (e) {
    statusEl.textContent = 'the phone did not answer';
  }
}

function closeThreadMenu() { threadMenuEl.hidden = true; }
document.addEventListener('click', e => {
  if (!threadMenuEl.hidden && !threadMenuEl.contains(e.target)) closeThreadMenu();
});
document.addEventListener('keydown', e => { if (e.key === 'Escape') closeThreadMenu(); });
window.addEventListener('resize', closeThreadMenu);

/**
 * Whether the phone puts a deleted conversation in its Deleted folder (true) or removes it at
 * once (false); null when the phone did not say. Asked at the moment of deleting rather than
 * remembered: the switch is on the phone and can change while this page is open. Unknown is
 * worded as the final delete, the warning that is never wrong to have given.
 */
async function deleteKeepsOnPhone() {
  try {
    const res = await api('/api/settings');
    if (!res.ok) return null;
    const s = await res.json();
    return typeof s.keepDeleted === 'boolean' ? s.keepDeleted : null;
  } catch (e) {
    return null;
  }
}

async function runThreadAction(t, action, label) {
  closeThreadMenu();
  // Not a state change, so it does not go down the action route.
  if (action === '@info') return showSafetyNumber(t);
  // Block, and a delete, ask first. Everything else is a toggle the same menu will undo.
  // Which delete it is depends on the phone's "Keep deleted conversations" switch, so the
  // page asks the phone first and words the question to match. The answer goes back with the
  // request, and the phone refuses it if the switch has changed in between.
  const request = { action };
  if (action === 'delete') {
    const kept = await deleteKeepsOnPhone();
    if (!confirm(kept
        ? 'Move this conversation to Deleted on the phone? It can be put back there, and is removed for good after 30 days.'
        : 'Delete this conversation? This cannot be undone.')) return;
    if (kept !== null) request.toFolder = kept;
  }
  if (action === 'block' && !confirm('Block ' + (t.title || 'this sender') + '?')) return;
  try {
    const res = await api('/api/threads/' + t.id + '/action', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json; charset=utf-8' },
      body: JSON.stringify(request)
    });
    if (!res.ok) {
      const d = await res.json().catch(() => ({}));
      statusEl.textContent = d.error || (label + ' did not work');
      return;
    }
    // The open thread has just been deleted or filed away; showing it still open invites
    // a reply into a conversation that is no longer there.
    if ((action === 'delete' || action === 'archive') && activeThreadId === t.id) {
      activeThreadId = null;
      lastMessagesSig = '';
      paneTitleEl.textContent = 'Select a conversation';
      messagesEl.innerHTML = '';
      bodyEl.disabled = true;
      crossBtnEl.hidden = true;
    }
    lastThreadsSig = '';
    await loadThreads();
  } catch (e) {
    statusEl.textContent = 'the phone did not answer';
  }
}

const archiveBtn = document.getElementById('archiveBtn');

archiveBtn.addEventListener('click', async () => {
  showingArchived = !showingArchived;
  archiveBtn.textContent = showingArchived ? '← Inbox' : 'Archived';
  // The open conversation may not be on the shelf being shown; leaving it open would put
  // a composer under a thread the list no longer contains.
  activeThreadId = null;
  lastMessagesSig = '';
  lastThreadsSig = '';
  messagesEl.innerHTML = '';
  paneTitleEl.textContent = 'Select a conversation';
  bodyEl.disabled = true;
  crossBtnEl.hidden = true;
  await loadThreads();
});

/**
 * The safety number for a one-to-one Signal thread, and whether the key behind it is still
 * the accepted one.
 *
 * A changed safety number is the one thing in a messenger worth interrupting someone for:
 * the key at the other end is not the key you last talked to, which is a reinstall or
 * somebody in the middle. Asked of the bridge each time rather than remembered, because a
 * stale safety number is worse than none -- it reassures.
 */
async function showSafetyNumber(t) {
  let d;
  try {
    const res = await api('/api/threads/' + t.id + '/info');
    d = await res.json();
  } catch (e) {
    statusEl.textContent = 'the phone did not answer';
    return;
  }
  const panel = document.getElementById('infoPanel');
  const body = document.getElementById('infoBody');
  body.innerHTML = '';

  const h = document.createElement('h2');
  h.textContent = d.error ? 'Safety number' : 'Safety number with ' + (d.title || 'this contact');
  body.append(h);

  if (d.error || d.pending) {
    const p = document.createElement('p');
    p.textContent = d.error ||
      'No safety number yet — one exists once you have exchanged a message with them ' +
      'on Signal from this account.';
    body.append(p);
  } else {
    // Monospaced and grouped in fives, the way Signal prints it, because the only thing
    // anyone does with a safety number is read it aloud to compare.
    const num = document.createElement('div');
    num.className = 'safetyNumber';
    num.textContent = d.safetyNumber;
    body.append(num);

    const state = document.createElement('p');
    if (d.changed) {
      state.className = 'changed';
      state.textContent = 'This has CHANGED since you last spoke. That is a reinstall, a ' +
        'new device, or someone in the middle. Check it with them over something other ' +
        'than Signal before trusting it.';
    } else {
      state.textContent = d.verified ? 'Marked verified.' : 'Not verified yet.';
    }
    body.append(state);
  }
  panel.hidden = false;
}

document.getElementById('infoClose').addEventListener('click', () => {
  document.getElementById('infoPanel').hidden = true;
});
document.addEventListener('keydown', e => {
  if (e.key === 'Escape') document.getElementById('infoPanel').hidden = true;
});

/* ── Settings ──────────────────────────────────────────────────────────────────
 * The phone's settings, minus the ones a browser has no business touching.
 *
 * Notifications, delayed sending, MMS compression, the signature, accent stripping,
 * screenshot blocking and link handling all act on the phone's own sending or its own
 * screen. A browser silently changing those is reaching past what it is, which is a
 * window onto the messages -- so they stay on the phone, where the person can see what
 * they are changing.
 *
 * Theme and Launcher live here too, rather than as their own buttons in the header. They
 * are settings, and a header with four buttons in it was three too many. */
const settingsBtnEl = document.getElementById('settingsBtn');
const settingsPanelEl = document.getElementById('settingsPanel');

function settingRow(label, note, checked, onChange) {
  const row = document.createElement('label');
  row.className = 'row';
  const box = document.createElement('input');
  box.type = 'checkbox';
  box.checked = !!checked;
  box.addEventListener('change', () => onChange(box.checked, box));
  const text = document.createElement('span');
  text.className = 'label';
  text.textContent = label;
  if (note) {
    const n = document.createElement('span');
    n.className = 'note';
    n.textContent = note;
    text.append(n);
  }
  row.append(box, text);
  return row;
}

function actionRow(label, note, run, danger) {
  const row = document.createElement('div');
  row.className = 'row act' + (danger ? ' danger' : '');
  const text = document.createElement('span');
  text.className = 'label';
  text.textContent = label;
  if (note) {
    const n = document.createElement('span');
    n.className = 'note';
    n.textContent = note;
    text.append(n);
  }
  row.append(text);
  row.addEventListener('click', run);
  return row;
}

function heading(text) {
  const h = document.createElement('h3');
  h.textContent = text;
  return h;
}

async function setSetting(name, value, box) {
  try {
    const res = await api('/api/settings', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json; charset=utf-8' },
      body: JSON.stringify({ name, value: String(value) })
    });
    if (!res.ok) {
      const d = await res.json().catch(() => ({}));
      statusEl.textContent = d.error || 'that did not stick';
      // Put the box back: it is showing a state the phone refused.
      if (box) box.checked = !value;
      return false;
    }
    lastThreadsSig = '';
    await loadThreads();
    return true;
  } catch (e) {
    statusEl.textContent = 'the phone did not answer';
    if (box) box.checked = !value;
    return false;
  }
}

async function openSettings() {
  settingsPanelEl.innerHTML = '';
  settingsPanelEl.hidden = false;

  // This browser's own preferences first: they answer instantly and do not depend on the
  // phone being reachable.
  settingsPanelEl.append(heading('This browser'));

  const theme = actionRow('Theme', null, () => { cycleTheme(); });
  const themeVal = document.createElement('span');
  themeVal.id = 'themeValue';
  themeVal.className = 'note';
  themeVal.textContent = themeLabel();
  theme.querySelector('.label').append(themeVal);
  settingsPanelEl.append(theme);

  settingsPanelEl.append(actionRow('Launcher',
    'Keep this as an app on this computer',
    () => { settingsPanelEl.hidden = true; window.showLauncherHelp(); }));

  settingsPanelEl.append(document.createElement('hr'));

  let s;
  try {
    const res = await api('/api/settings');
    s = await res.json();
  } catch (e) {
    settingsPanelEl.append(heading('Phone'));
    const p = document.createElement('div');
    p.className = 'row';
    p.textContent = 'The phone did not answer.';
    settingsPanelEl.append(p);
    return;
  }

  settingsPanelEl.append(heading('Conversations'));
  settingsPanelEl.append(settingRow('Unread at the top', null, s.unreadAtTop,
    (v, b) => setSetting('unreadAtTop', v, b)));
  settingsPanelEl.append(actionRow('Blocked', 'Who is blocked, and how to undo it', () => {
    settingsPanelEl.hidden = true;
    showBlocked();
  }));

  settingsPanelEl.append(heading('Signal'));
  // Account only while Signal is actually on. The relay refuses it when off, and offering
  // a row that answers "Signal is off" is worse than not offering it.
  if (s.signalConfigured && s.signalEnabled) {
    settingsPanelEl.append(actionRow('Account',
      'The number, and the devices on it', () => {
        settingsPanelEl.hidden = true;
        showSignalAccount();
      }));
  }
  if (!s.signalConfigured) {
    const p = document.createElement('div');
    p.className = 'row';
    p.innerHTML = '<span class="label">Signal is not set up on the phone' +
      '<span class="note">Pair one from the left pane</span></span>';
    settingsPanelEl.append(p);
  } else {
    settingsPanelEl.append(settingRow('Show Signal conversations', null, s.signalEnabled,
      (v, b) => setSetting('signalEnabled', v, b).then(ok => { if (ok) openSettings(); })));
    // The two below only mean anything while Signal is on, so they appear with it. A
    // control that does nothing is a question the reader has to answer for themselves.
    if (s.signalEnabled) {
      settingsPanelEl.append(settingRow('One conversation list',
        'Off keeps SMS and Signal apart', s.signalWeave,
        (v, b) => setSetting('signalWeave', v, b)));
      settingsPanelEl.append(settingRow('Send read receipts', null, s.signalReadReceipts,
        (v, b) => setSetting('signalReadReceipts', v, b)));
    }
  }

  settingsPanelEl.append(heading('Desktop Sync'));
  settingsPanelEl.append(settingRow('VPN only',
    'Refuse connections that do not come through a VPN', s.vpnOnly,
    (v, b) => setSetting('vpnOnly', v, b)));

  settingsPanelEl.append(document.createElement('hr'));
  settingsPanelEl.append(heading('Phone'));
  settingsPanelEl.append(actionRow('Scheduled messages',
    'Waiting to go out later', () => {
      settingsPanelEl.hidden = true;
      showScheduled();
    }));
  settingsPanelEl.append(actionRow('Sync messages',
    'Re-read Android\u2019s own SMS store', async () => {
      settingsPanelEl.hidden = true;
      statusEl.textContent = 'syncing on the phone\u2026';
      try {
        await api('/api/sync', { method: 'POST' });
        statusEl.textContent = 'sync started';
      } catch (e) {
        statusEl.textContent = 'the phone did not answer';
      }
    }));
}

/**
 * Messages waiting to go out later.
 *
 * Listed and cancellable, not composed. Scheduling one needs a date and time picker and a
 * decision about whose clock it is -- the browser's or the phone's, which are not always
 * the same -- and the thing worth having first is being able to see something is queued
 * and stop it. A message you cannot see is the one that goes out when you did not want it.
 */
async function showScheduled() {
  const panel = document.getElementById('infoPanel');
  const body = document.getElementById('infoBody');
  body.innerHTML = '';
  body.append(heading2('Scheduled messages'));

  let list;
  try {
    const res = await api('/api/scheduled');
    list = (await res.json()).scheduled || [];
  } catch (e) {
    const p = document.createElement('p');
    p.textContent = 'The phone did not answer.';
    body.append(p);
    panel.hidden = false;
    return;
  }

  if (!list.length) {
    const p = document.createElement('p');
    p.textContent = 'Nothing is waiting to go out.';
    body.append(p);
    panel.hidden = false;
    return;
  }

  const wrap = document.createElement('div');
  wrap.id = 'schedList';
  list.forEach(m => {
    const row = document.createElement('div');
    row.className = 'schedRow';

    const meta = document.createElement('div');
    meta.className = 'schedMeta';
    meta.textContent = new Date(m.date).toLocaleString() + ' \u2192 ' + (m.to || 'unknown') +
      (m.rail === 'signal' ? '  \u00b7 Signal' : '');
    row.append(meta);

    const text = document.createElement('div');
    text.className = 'schedBody';
    text.textContent = m.body ||
      (m.attachments ? '(' + m.attachments + ' attachment' + (m.attachments === 1 ? '' : 's') + ')' : '(empty)');
    row.append(text);

    const cancel = document.createElement('button');
    cancel.type = 'button';
    cancel.className = 'danger';
    cancel.textContent = 'Cancel';
    cancel.addEventListener('click', async () => {
      if (!confirm('Cancel this scheduled message? It will not be sent.')) return;
      cancel.disabled = true;
      try {
        const res = await api('/api/scheduled/' + m.id + '/cancel', { method: 'POST' });
        if (!res.ok) { statusEl.textContent = 'could not cancel that'; cancel.disabled = false; return; }
        row.remove();
        if (!wrap.children.length) {
          const p = document.createElement('p');
          p.textContent = 'Nothing is waiting to go out.';
          body.append(p);
        }
      } catch (e) {
        statusEl.textContent = 'the phone did not answer';
        cancel.disabled = false;
      }
    });
    row.append(cancel);
    wrap.append(row);
  });
  body.append(wrap);
  panel.hidden = false;
}

/**
 * The Signal account behind the bridge: its number and the devices signed in to it.
 *
 * Read-only. Removing a device is destructive and irreversible from here, and belongs
 * where the person can see the account they are doing it to. Listing them is still worth
 * having: a device on the account that should not be there is exactly the sort of thing
 * nobody notices until they go looking.
 */
async function showSignalAccount() {
  const panel = document.getElementById('infoPanel');
  const body = document.getElementById('infoBody');
  body.innerHTML = '';
  body.append(heading2('Signal account'));

  let d;
  try {
    const res = await api('/api/signal/account');
    d = await res.json();
  } catch (e) {
    const p = document.createElement('p');
    p.textContent = 'The phone did not answer.';
    body.append(p);
    panel.hidden = false;
    return;
  }

  if (d.error) {
    const p = document.createElement('p');
    p.textContent = d.error;
    body.append(p);
    panel.hidden = false;
    return;
  }

  const num = document.createElement('div');
  num.className = 'acctNumber';
  num.textContent = d.number || '(no number)';
  body.append(num);

  const h = document.createElement('p');
  h.textContent = (d.devices || []).length === 1
    ? 'One device is signed in.'
    : (d.devices || []).length + ' devices are signed in.';
  body.append(h);

  const list = document.createElement('div');
  list.id = 'devList';
  (d.devices || []).forEach(dev => {
    const row = document.createElement('div');
    row.className = 'devRow';
    const name = document.createElement('div');
    name.className = 'devName';
    name.textContent = dev.name + (dev.primary ? '  \u00b7  primary' : '');
    row.append(name);
    if (dev.created) {
      const when = document.createElement('div');
      when.className = 'devMeta';
      when.textContent = 'added ' + new Date(dev.created).toLocaleDateString();
      row.append(when);
    }
    list.append(row);
  });
  body.append(list);
  panel.hidden = false;
}

/**
 * Who is blocked, and a way back.
 *
 * The row menu could block someone and nothing could show it afterwards, so a block made
 * by a mis-click was invisible and permanent from the browser -- the same shape of hole as
 * offering Archive with nowhere for archived conversations to go.
 *
 * SMS only, because Signal's block lives on the account rather than on a row this phone
 * holds. The panel says so rather than showing a short list that looks complete.
 */
async function showBlocked() {
  const panel = document.getElementById('infoPanel');
  const body = document.getElementById('infoBody');
  body.innerHTML = '';
  body.append(heading2('Blocked'));

  let list;
  try {
    list = (await (await api('/api/blocked')).json()).blocked || [];
  } catch (e) {
    const p = document.createElement('p');
    p.textContent = 'The phone did not answer.';
    body.append(p);
    panel.hidden = false;
    return;
  }

  const note = document.createElement('p');
  note.textContent = 'SMS only \u2014 a Signal block lives on the Signal account, not here.';
  body.append(note);

  if (!list.length) {
    const p = document.createElement('p');
    p.textContent = 'Nobody is blocked.';
    body.append(p);
    panel.hidden = false;
    return;
  }

  const wrap = document.createElement('div');
  wrap.id = 'blockedList';
  list.forEach(c => {
    const row = document.createElement('div');
    row.className = 'schedRow';
    const name = document.createElement('div');
    name.className = 'schedBody';
    name.textContent = c.title || '(no name)';
    row.append(name);
    if (c.snippet) {
      const sn = document.createElement('div');
      sn.className = 'schedMeta';
      sn.textContent = c.snippet;
      row.append(sn);
    }
    const un = document.createElement('button');
    un.type = 'button';
    un.textContent = 'Unblock';
    un.addEventListener('click', async () => {
      un.disabled = true;
      try {
        const res = await api('/api/threads/' + c.id + '/action', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json; charset=utf-8' },
          body: JSON.stringify({ action: 'unblock' })
        });
        if (!res.ok) { statusEl.textContent = 'could not unblock'; un.disabled = false; return; }
        row.remove();
        lastThreadsSig = '';
        loadThreads();
        if (!wrap.children.length) {
          const p = document.createElement('p');
          p.textContent = 'Nobody is blocked.';
          body.append(p);
        }
      } catch (e) {
        statusEl.textContent = 'the phone did not answer';
        un.disabled = false;
      }
    });
    row.append(un);
    wrap.append(row);
  });
  body.append(wrap);
  panel.hidden = false;
}

/** The info panel's own heading, kept separate from the settings menu's small caps. */
function heading2(text) {
  const h = document.createElement('h2');
  h.textContent = text;
  return h;
}

settingsBtnEl.addEventListener('click', () => {
  if (settingsPanelEl.hidden) openSettings();
  else settingsPanelEl.hidden = true;
});
document.addEventListener('click', e => {
  if (settingsPanelEl.hidden) return;
  if (!settingsPanelEl.contains(e.target) && !settingsBtnEl.contains(e.target)) {
    settingsPanelEl.hidden = true;
  }
});
document.addEventListener('keydown', e => {
  if (e.key === 'Escape') settingsPanelEl.hidden = true;
});

markAllBtn.addEventListener('click', async () => {
  markAllBtn.disabled = true;
  try {
    const res = await api('/api/mark-all-read', { method: 'POST' });
    if (!res.ok) statusEl.textContent = 'mark all read did not work';
    lastThreadsSig = '';
    await loadThreads();
  } catch (e) {
    statusEl.textContent = 'the phone did not answer';
  } finally {
    markAllBtn.disabled = false;
  }
});

async function selectThread(id, title, find, pairWith) {
  stashDraft(); // capture unsent text for the thread we're leaving, before it changes
  clearReply();
  exitComposeMode();
  lastMessagesSig = ''; // force a fresh render for the newly opened thread
  // Opened from a search hit: the match may be a long way back, and the usual page is the
  // most recent 300. Reach for the whole conversation rather than land the reader at the
  // bottom of it with nothing highlighted.
  setFind(find || '');
  messageLimit = findQuery ? 5000 : 300;
  hasMoreMessages = false;
  activeThreadId = id;
  // Cleared on every deliberate choice, and set straight back when this IS the crossing --
  // the caller already knows which half it came from. Waiting for the /cross round trip to
  // say so left the list unlit for as long as the phone took to answer, which on a tailnet
  // is long enough to look like the bug it was meant to fix.
  activePairId = pairWith === undefined ? null : pairWith;
  renderThreads();
  activeThreadRail = (lastThreads.find(t => t.id === id) || {}).rail || 'sms';
  activeThreadTitle = title || '';
  paneTitleEl.textContent = activeThreadTitle || 'Conversation';
  bodyEl.disabled = false;
  // Restore before the awaits below so the box is right immediately, not a beat later
  bodyEl.value = drafts[String(id)] || '';
  clearAttachments();
  autoGrow();
  // Wrapped, because this runs on a click rather than on the poll loop, and the poll loop
  // is the only thing that was catching. Over a tailnet to a phone on mobile data an
  // unreachable moment is ordinary, and without this one throws out of the middle of the
  // sequence: the title says the new conversation, the composer is enabled and pointed at
  // it, and the messages below are still the last one's. The status line already reports
  // the connection, so the honest thing is to leave the pane empty rather than wrong.
  try {
    await loadMessages();
    // Reading it here should clear the unread dot and notification on the phone too
    await markThreadRead(id);
    await loadThreads();
  } catch (e) {
    if (activeThreadId === id) {
      messagesEl.innerHTML = '';
      statusEl.textContent = 'could not load that conversation';
    }
  }
  loadCrossRail(id);
}

/**
 * The phone's rail badge, in the browser: if the person in this thread also has a
 * conversation on the other rail, offer a way across to it.
 *
 * Asked once when a thread is opened rather than sent with the list. The list is hundreds
 * of rows and polls every few seconds, and a directory lookup per row per tick is a lot of
 * work to answer a question about the one thread being read. Not awaited by selectThread
 * either -- the badge appearing a moment late is better than the messages arriving late.
 */
/**
 * Find within the open conversation.
 *
 * The list already said how many messages in a conversation matched; this is what makes
 * that number worth anything. Matching is done here rather than on the phone because the
 * messages are already in the page -- and the phone's own search decides which
 * conversations to offer, which is a different question.
 */
function setFind(query) {
  findQuery = (query || '').trim();
  findIndex = 0;
  findEls = [];
  findBarEl.hidden = !findQuery && !findBarEl.dataset.open;
  if (findFieldEl.value !== findQuery) findFieldEl.value = findQuery;
  if (findQuery) findBarEl.hidden = false;
  updateFindCount();
}

function collectFindMatches() {
  findEls = findQuery
    ? Array.from(messagesEl.querySelectorAll('.msg.match'))
    : [];
  if (findIndex >= findEls.length) findIndex = Math.max(0, findEls.length - 1);
  updateFindCount();
}

function updateFindCount() {
  const disabled = findEls.length === 0;
  findPrevEl.disabled = disabled;
  findNextEl.disabled = disabled;
  findCountEl.textContent = !findQuery ? ''
    : findEls.length ? (findIndex + 1) + ' of ' + findEls.length
    : 'none';
}

/** Show match [findIndex], newest first, and mark it as the one being looked at. */
function showFindMatch() {
  findEls.forEach(el => el.classList.remove('current'));
  const el = findEls[findIndex];
  if (!el) return;
  el.classList.add('current');
  el.scrollIntoView({ block: 'center' });
  updateFindCount();
}

function stepFind(by) {
  if (!findEls.length) return;
  findIndex = (findIndex + by + findEls.length) % findEls.length;
  showFindMatch();
}

findFieldEl.addEventListener('input', () => {
  findBarEl.dataset.open = '1';
  setFind(findFieldEl.value);
  // Re-render so the highlights follow what is typed; the signature guard would
  // otherwise decide nothing had changed.
  lastMessagesSig = '';
  loadMessages().then(() => { if (findEls.length) showFindMatch(); });
});
findFieldEl.addEventListener('keydown', e => {
  if (e.key === 'Enter') { e.preventDefault(); stepFind(e.shiftKey ? -1 : 1); }
  if (e.key === 'Escape') closeFind();
});
// Ctrl/Cmd-F while a conversation is open, which is where a reader's hand already goes.
// The browser's own find searches the page, and the page holds one screen of the thread.
document.addEventListener('keydown', e => {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'f' && activeThreadId !== null) {
    e.preventDefault();
    findBarEl.dataset.open = '1';
    findBarEl.hidden = false;
    findFieldEl.focus();
    findFieldEl.select();
  }
});
findPrevEl.addEventListener('click', () => stepFind(-1));
findNextEl.addEventListener('click', () => stepFind(1));
findCloseEl.addEventListener('click', closeFind);

function closeFind() {
  delete findBarEl.dataset.open;
  setFind('');
  findBarEl.hidden = true;
  lastMessagesSig = '';
  loadMessages();
}

async function loadCrossRail(id) {
  crossBtnEl.hidden = true;
  crossTarget = null;
  try {
    const res = await api('/api/threads/' + id + '/cross');
    if (!res.ok) return;
    const d = await res.json();
    // The thread may have been changed while this was in flight.
    if (!d.found || activeThreadId !== id) return;
    if (d.found) {
      crossTarget = d;
      // The pair is what is engaged, not just this half. Without this, crossing left the
      // list with nothing lit -- the row for the thread now on screen is the one the merge
      // hides, and the row that is shown is its other half.
      activePairId = d.id;
      renderThreads();
      // The rail this thread IS on, not the one the badge leads to. That is the phone's
      // convention -- there the badge doubles as a rail marker, showing "Signal" plain
      // when there is nowhere to cross and gaining an arrow when there is -- and the
      // browser was doing the opposite. Which made it contradict itself as well as the
      // phone: a Signal thread's row in the list is badged "Signal" while its own header
      // said "SMS", for the same conversation.
      const here = activeThreadRail === 'signal' ? 'Signal' : 'SMS';
      const there = d.label;
      crossBtnEl.textContent = here + ' \u203a';
      crossBtnEl.title = (d.linked
        ? 'Linked by hand — right-click to unlink. '
        : '') + 'Go to their ' + there + ' conversation';
      crossBtnEl.hidden = false;
    } else if (d.canLink) {
      // No counterpart found by number, but this thread could have one. Matching only
      // ever links two rails on the same number, so a contact whose Signal shares no
      // number has no crossing at all -- this is how one gets made.
      crossTarget = null;
      crossBtnEl.textContent = 'Link\u2026';
      crossBtnEl.title = 'Tie this to the same person\u2019s conversation on the other rail';
      crossBtnEl.hidden = false;
    }
  } catch (e) { /* no badge is the right failure here */ }
}

crossBtnEl.addEventListener('click', () => {
  // The half being left is the pair, and it is known here without asking the phone.
  if (crossTarget) selectThread(crossTarget.id, crossTarget.title, '', activeThreadId);
  else openLinkPicker();
});

// Right-click an established link to break it, which is the only way back out.
crossBtnEl.addEventListener('contextmenu', async e => {
  e.preventDefault();
  if (!crossTarget || !crossTarget.linked) return;
  if (!confirm('Unlink these two conversations?')) return;
  await api('/api/threads/' + activeThreadId + '/link', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json; charset=utf-8' },
    body: JSON.stringify({ other: '0' })
  });
  loadCrossRail(activeThreadId);
});

/**
 * Pick the conversation on the other rail that belongs to the same person.
 *
 * Offered only where matching found nothing, and it is the reader asserting the pairing
 * rather than the app inferring one -- which is the whole point, since the case this
 * exists for is a contact Signal will not give us a number for.
 */
function openLinkPicker() {
  const fromSignal = activeThreadRail === 'signal';
  const candidates = lastThreads
    .filter(t => (fromSignal ? t.rail === 'sms' : t.rail === 'signal'))
    .filter(t => t.id !== activeThreadId);

  const panel = document.getElementById('infoPanel');
  const body = document.getElementById('infoBody');
  body.innerHTML = '';

  const h = document.createElement('h2');
  h.textContent = fromSignal ? 'Link to an SMS conversation' : 'Link to a Signal conversation';
  body.append(h);

  const why = document.createElement('p');
  why.textContent = 'Signal shares no phone number for this contact, so nothing can pair ' +
    'the two automatically. Choosing here says they are the same person.';
  body.append(why);

  const filter = document.createElement('input');
  filter.type = 'text';
  filter.id = 'linkFilter';
  filter.placeholder = 'Filter by name';
  body.append(filter);

  const list = document.createElement('div');
  list.id = 'linkList';
  body.append(list);

  const draw = () => {
    const q = filter.value.trim().toLowerCase();
    list.innerHTML = '';
    const shown = candidates
      .filter(t => !q || (t.title || '').toLowerCase().includes(q))
      .slice(0, 60);
    if (!shown.length) {
      const none = document.createElement('p');
      none.textContent = 'Nothing matches.';
      list.append(none);
      return;
    }
    shown.forEach(t => {
      const b = document.createElement('button');
      b.type = 'button';
      b.textContent = t.title || '(no name)';
      b.addEventListener('click', () => linkTo(t));
      list.append(b);
    });
  };
  filter.addEventListener('input', draw);
  draw();

  panel.hidden = false;
  filter.focus();
}

async function linkTo(other) {
  document.getElementById('infoPanel').hidden = true;
  try {
    const res = await api('/api/threads/' + activeThreadId + '/link', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json; charset=utf-8' },
      body: JSON.stringify({ other: String(other.id) })
    });
    if (!res.ok) {
      const d = await res.json().catch(() => ({}));
      statusEl.textContent = d.error || 'could not link those';
      return;
    }
    loadCrossRail(activeThreadId);
  } catch (e) {
    statusEl.textContent = 'the phone did not answer';
  }
}

/** Tell the phone this thread has been read (clears its notification + badge). */
async function markThreadRead(id) {
  if (id === null || id === undefined) return;
  try {
    await api('/api/threads/' + id + '/read', { method: 'POST' });
  } catch (e) {
    console.warn('mark read failed', e);
  }
}

async function loadMessages() {
  if (activeThreadId === null) return;
  // Which thread this request is for. Read once, up front, and checked again on arrival:
  // the fetch is a round trip to the phone and the reader can pick another conversation
  // while it is in flight. Read a second time afterwards, as this did, and one thread's
  // messages get rendered under another thread's identity -- the wrong conversation on
  // screen, with a signature that says it is the right one, so the next poll leaves it
  // there.
  const forThread = activeThreadId;
  const { data: payload } = await getPolled('/api/threads/' + forThread + '/messages?limit=' + messageLimit);
  if (!payload || activeThreadId !== forThread) return;
  // Response used to be a bare array; it's now {total, hasMore, messages}
  const messages = Array.isArray(payload) ? payload : (payload.messages || []);
  hasMoreMessages = Array.isArray(payload) ? false : !!payload.hasMore;

  // The poll runs every few seconds. Rebuilding the DOM each time would throw away
  // the reader's scroll position (and any in-flight image loads), so bail out when
  // nothing has actually changed.
  // Reactions are in it too: one arriving on an older message changes nothing else, and
  // without them the page never drew it until a new message came.
  // So is each message's status. A message going from sending to sent, or to not sent, keeps
  // its id and its date, so without it the page went on saying "sending…" under a message
  // that had gone, until the reader opened another conversation and came back (issue #4).
  const sig = forThread + ':' + messageLimit + ':' + messages.length + ':' +
    (messages.length ? messages[messages.length - 1].id + ':' + messages[messages.length - 1].date : '') + ':' +
    // And its words: an edit keeps the id, the date and the status, so without them an edited
    // message went on showing what it said before until another conversation was opened.
    messages.map(m => (m.status || '') + (m.edited ? 'e' : '') + (m.body || '') + (m.reactions || []).map(r => r.emoji + r.count + (r.mine ? '*' : '') + (r.names || []).join(',')).join('')).join('|');
  if (sig === lastMessagesSig) return;
  const isNewThread = !lastMessagesSig.startsWith(forThread + ':');
  lastMessagesSig = sig;

  // Only auto-scroll if they're already reading the bottom (or just opened the
  // thread) — otherwise scrolling up to read history gets yanked back down.
  const nearBottom = messagesEl.scrollHeight - messagesEl.scrollTop - messagesEl.clientHeight < 120;

  messagesEl.innerHTML = '';

  // Let the reader reach history older than the current page
  if (hasMoreMessages) {
    const more = document.createElement('button');
    more.type = 'button';
    more.id = 'loadMore';
    more.textContent = 'Load earlier messages';
    more.addEventListener('click', async () => {
      more.disabled = true;
      more.textContent = 'Loading…';
      // Anchor on distance-from-bottom: prepending older messages changes
      // scrollHeight, so keeping scrollTop would visibly jump the view.
      const fromBottom = messagesEl.scrollHeight - messagesEl.scrollTop;
      messageLimit += 300;
      await loadMessages();
      messagesEl.scrollTop = messagesEl.scrollHeight - fromBottom;
    });
    messagesEl.append(more);
  }

  // Walks with the loop so each message can be compared with the one above it.
  let previousSubId = null;

  messages.forEach(m => {
    const wrap = document.createElement('div');
    wrap.className = 'msg' + (m.isMe ? ' me' : '');
    const inner = document.createElement('div');
    inner.className = 'stack';
    const bubble = document.createElement('div');
    bubble.className = 'bubble';
    const text = (m.body || '').trim();
    if (text) appendStyled(bubble, m.body || '', m.styles || []);
    if (findQuery && text.toLowerCase().includes(findQuery.toLowerCase())) {
      wrap.classList.add('match');
    }

    // A view-once photo leaves a row with no body and no attachment, deliberately: the
    // bridge keeps it so the conversation does not have a silent hole where a message was.
    // Drawn without a marker that is the hole anyway, and indistinguishable from something
    // failing to load.
    if (!text && m.viewOnce) {
      const note = document.createElement('div');
      note.className = 'viewOnce';
      note.textContent = '\u{1F441} View-once photo. Not kept.';
      bubble.append(note);
    }

    // What this message replies to, above the text and in the muted colour so it reads as
    // context rather than as another message. The phone resolved it -- it holds the whole
    // thread, while this page holds one page of it.
    if (m.quote) {
      const q = document.createElement('div');
      q.className = 'quote';
      q.textContent = m.quote.missing
        ? (m.quote.group
          ? '\u21b3 Replying to a message in ' + m.quote.group + ' that is not on this phone'
          : '\u21b3 Replying to a message from before this thread synced')
        : '\u21b3 ' + m.quote.from + (m.quote.group ? ' \u00b7 ' + m.quote.group : '') + ': ' + (m.quote.body || '(a picture)');
      bubble.prepend(q);
    }

    // Reactions on this message, ours and others'. Under the bubble and OUTSIDE it, after
    // any picture: inside, a reaction sat between the caption and the photo and read as
    // part of what was sent -- and an empty message's bubble is cleared below, taking a
    // reaction drawn inside it along with it.
    let chips = null;
    if ((m.reactions || []).length) {
      chips = document.createElement('div');
      chips.className = 'reactions';
      // One span per emoji, so hovering one says who put it there.
      m.reactions.forEach((r, i) => {
        if (i) chips.append('  ');
        const chip = document.createElement('span');
        chip.textContent = r.count === 1 ? r.emoji : r.emoji + '\u00a0' + r.count;
        if ((r.names || []).length) chip.title = r.names.join(', ');
        chips.append(chip);
      });
    }

    // Attachments, on either rail — without these a picture message is just an empty
    // bubble. Each row says where to fetch itself, because MMS parts and Signal
    // attachments live in different places and answer on different routes; the drawing
    // below does not need to know which is which.
    // Several pictures on one message are an album: two across as square tiles, as the
    // phone draws them, rather than a column of full-size pictures. A click still opens
    // each one in the lightbox. Anything that is not a picture stays in the bubble.
    const pictures = (m.attachments || []).filter(att => att.url && att.isImage).length;
    let album = null;
    if (pictures > 1) {
      album = document.createElement('div');
      album.className = 'album';
      bubble.append(album);
    }
    (m.attachments || []).forEach(att => {
        // Our own sent Signal attachments carry no id: Signal assigns one on upload and
        // never reports it back, so there is nothing to fetch. Say the message carried
        // something rather than drawing a broken picture.
        if (!att.url) {
          const note = document.createElement('div');
          note.className = 'attachLink';
          note.textContent = '📎 ' + (att.label || att.type || 'Attachment');
          bubble.append(note);
          return;
        }
        // No token in the address: the cookie the phone set at startSession() proves it.
        const src = att.url;
        if (att.isImage) {
          const img = document.createElement('img');
          img.className = 'attach';
          // Deliberately NOT loading="lazy": the bubble starts at zero height, so the
          // lazy heuristic never fires and the image sits at complete=false forever.
          img.alt = att.label || 'Picture';
          img.src = src;
          // If it genuinely fails, fall back to a link rather than showing nothing
          img.addEventListener('error', () => {
            const a = document.createElement('a');
            a.className = 'attachLink';
            a.href = img.src;
            a.target = '_blank';
            a.rel = 'noopener';
            a.textContent = '📎 ' + (att.label || 'Picture');
            img.replaceWith(a);
          });
          (album || bubble).append(img);
        } else if (att.isVideo) {
          // Played here rather than handed over as a link. The phone serves parts with
          // a length and answers range requests now, which is what a video element needs
          // before it will play anything at all.
          const video = document.createElement('video');
          video.className = 'attach';
          video.controls = true;
          video.preload = 'metadata';
          video.playsInline = true;
          video.src = src;
          // Some MMS video is in codecs no browser decodes. Say so and offer the file,
          // rather than leaving a black rectangle that never explains itself.
          video.addEventListener('error', () => {
            const wrap = document.createElement('div');
            wrap.className = 'attachLink';
            const a = document.createElement('a');
            a.href = video.src;
            a.target = '_blank';
            a.rel = 'noopener';
            a.textContent = '🎬 ' + (att.label || 'Video');
            wrap.append(a, document.createTextNode(' — this browser cannot play it; save it instead'));
            video.replaceWith(wrap);
          });
          bubble.append(video);
        } else if (att.isAudio) {
          // Played here, like video, and for the same reason: the phone serves parts with a
          // length and answers range requests, which is what a media element needs. Before
          // this, a voice note was a download link in the browser -- the one place it still
          // was, once the phone had stopped doing that.
          const audio = document.createElement('audio');
          audio.className = 'attach';
          audio.controls = true;
          audio.preload = 'metadata';
          audio.src = src;
          // A voice note is something somebody said; an audio file is something they
          // attached. Worth the distinction here as on the phone.
          const caption = document.createElement('div');
          caption.className = 'attachLink';
          caption.textContent = att.isVoice ? '🎙 Voice message' : ('🎵 ' + (att.label || att.type));
          // Not every codec plays everywhere -- AMR from MMS in particular is one most
          // browsers will not decode. Say so and offer the file rather than leaving a
          // player that silently does nothing when pressed.
          audio.addEventListener('error', () => {
            const wrap = document.createElement('div');
            wrap.className = 'attachLink';
            const a = document.createElement('a');
            a.href = audio.src;
            a.target = '_blank';
            a.rel = 'noopener';
            a.textContent = (att.isVoice ? '🎙 ' : '🎵 ') + (att.label || att.type);
            wrap.append(a, document.createTextNode(' — this browser cannot play it; save it instead'));
            audio.replaceWith(wrap);
            caption.remove();
          });
          bubble.append(caption, audio);
        } else {
          const link = document.createElement('a');
          link.className = 'attachLink';
          link.href = src;
          link.target = '_blank';
          link.rel = 'noopener';
          link.textContent = '📎 ' + (att.label || att.type);
          bubble.append(link);
        }
      });

    if (!text && !(m.attachments || []).length) bubble.textContent = '';

    // A message that did not go has to say so. The phone knows within a second or two —
    // a SIM it cannot send on, no radio — and until this was here the bubble looked
    // exactly like one that had gone, so the failure was only ever visible on the phone.
    // The dashed edge carries it without colour, which is the whole palette here anyway.
    if (m.status === 'failed') bubble.classList.add('failed');

    const stamp = document.createElement('div');
    stamp.className = 'stamp';
    // Which SIM carried it, on the phones where that is a question at all. Marked where
    // it changes and on the first message shown, which is the phone's own rule plus the
    // one case the phone does not have: paging back through history arrives mid-thread,
    // and a run of messages whose mark scrolled off above is a run with no answer on it.
    // A reader with a work number and a personal one is looking for the switch, so the
    // switch is what gets drawn rather than a label on every bubble.
    const sim = sims.length > 1 ? simLabel(m.subId) : null;
    const marksSim = sim !== null && (previousSubId === null || String(m.subId) !== String(previousSubId));
    previousSubId = m.subId;

    stamp.textContent = formatTime(m.date, true)
      + (m.status === 'failed' ? ' · not sent'
        : m.status === 'sending' ? ' · sending…'
        : '')
      + (m.edited ? ' · edited' : '')
      + (marksSim ? ' · ' + sim : '')
      // A disappearing message says when it goes. Without it a thread that empties itself
      // is indistinguishable from one that lost something, and the reader has no way to
      // know a message they are looking at is on a clock.
      + (m.expiresAt ? ' · ' + expiryLabel(m.expiresAt) : '');
    // In a group the phone sends who each received message is from; one-to-one threads
    // send nothing, because the name is already at the top of the screen.
    if (m.from) {
      const who = document.createElement('div');
      who.className = 'who';
      who.textContent = m.from;
      inner.append(who, bubble);
    } else {
      inner.append(bubble);
    }
    if (chips) inner.append(chips);
    inner.append(stamp);
    // The phone opens a message's actions with a long press; on a desktop that is the
    // right-click, and a long press on a touchscreen still arrives as one.
    wrap.addEventListener('contextmenu', e => {
      e.preventDefault();
      openMessageMenu(m, e.clientX, e.clientY, selectionWithin(wrap));
    });
    wrap.append(inner);
    messagesEl.append(wrap);
  });
  // Matches are collected after the list exists, and the newest one is where a reader
  // starting from a search result wants to land -- not the bottom of the conversation,
  // which is the place they already knew about.
  collectFindMatches();
  if (findEls.length) {
    if (isNewThread) findIndex = findEls.length - 1;
    showFindMatch();
  } else if (isNewThread || nearBottom) {
    messagesEl.scrollTop = messagesEl.scrollHeight;
  }
}

/* ── Picture viewer ────────────────────────────────────────────────────────────
 * Click any MMS image to see it at full size. The handler is delegated off
 * #messages rather than bound per-<img>, so it keeps working across the poll's
 * DOM rebuilds and the "Load earlier messages" paging without any rebinding. */
const lightboxEl = document.getElementById('lightbox');
const lbImgEl = document.getElementById('lbImg');
const lbOpenEl = document.getElementById('lbOpen');

// Scale the picture to fit the window (minus the 40px padding), keeping its
// shape. Small pictures are enlarged too, but at most to twice their real size:
// past that, a carrier-shrunk group MMS picture just turns to blur.
const LIGHTBOX_MAX_UPSCALE = 2;
function fitLightbox() {
  const w = lbImgEl.naturalWidth, h = lbImgEl.naturalHeight;
  if (!w || !h || lightboxEl.hidden) return;
  const scale = Math.min(LIGHTBOX_MAX_UPSCALE,
      (window.innerWidth - 80) / w, (window.innerHeight - 80) / h);
  lbImgEl.style.width = Math.max(1, Math.floor(w * scale)) + 'px';
  lbImgEl.style.height = Math.max(1, Math.floor(h * scale)) + 'px';
}
lbImgEl.addEventListener('load', fitLightbox);
window.addEventListener('resize', fitLightbox);

function openLightbox(src, alt) {
  lbImgEl.style.width = lbImgEl.style.height = '';
  lbImgEl.src = src;
  lbImgEl.alt = alt || '';
  lbOpenEl.href = src;
  lightboxEl.hidden = false;
}

function closeLightbox() {
  lightboxEl.hidden = true;
  // Drop the src so a large picture isn't kept decoded behind an invisible overlay
  lbImgEl.removeAttribute('src');
}

messagesEl.addEventListener('click', e => {
  const img = e.target.closest('img.attach');
  if (img) openLightbox(img.src, img.alt);
});

lightboxEl.addEventListener('click', e => {
  // Let the "open full size" link do its job; a click anywhere else dismisses.
  if (!e.target.closest('#lbOpen')) closeLightbox();
});

// Capture phase + stopPropagation so Escape closes the viewer instead of also
// reaching the search/recipient fields' own Escape handlers underneath it.
document.addEventListener('keydown', e => {
  if (e.key === 'Escape' && !lightboxEl.hidden) {
    e.stopPropagation();
    closeLightbox();
  }
}, true);

composerEl.addEventListener('submit', async e => {
  e.preventDefault();
  const text = bodyEl.value.trim();
  // A picture with no caption is a perfectly good message.
  if (!text && pending.length === 0) return;

  if (composeMode) {
    const to = resolveRecipient();
    if (!to) {
      toFieldEl.focus();
      return;
    }
    sendEl.disabled = true;
    // A string, so the JSON and multipart encodings carry it the same way. Left out
    // entirely when there is no choice to make, so a one-SIM phone sends what it always did.
    const fields = { to: to, body: text };
    if (activeThreadRail !== 'signal' && sims.length > 1 && simFieldEl.value) {
      fields.subId = simFieldEl.value;
    }
    const res = await api('/api/compose', Object.assign(
      { method: 'POST' },
      sendRequestBody(fields)
    ));
    updateSendEnabled();
    if (!res.ok) {
      await reportSendFailure(res);
      return;
    }
    const result = await res.json().catch(() => ({}));
    clearSendFailure();
    bodyEl.value = '';
    clearAttachments();
    autoGrow();
    exitComposeMode();
    await loadThreads();
    // Jump into the conversation that was just created, if the phone told us which.
    if (result.threadId) {
      await selectThread(result.threadId, to);
    } else {
      paneTitleEl.textContent = 'Sent';
    }
    return;
  }

  if (activeThreadId === null) return;
  // Pin the thread for the duration of the request: they can switch conversations
  // while it's in flight, and the draft that gets cleared must be the one that was
  // actually sent, not whatever is on screen when the response lands.
  const sentThreadId = activeThreadId;
  sendEl.disabled = true;
  const fields = Object.assign({ body: text }, replyFields(sentThreadId));
  const res = await api('/api/threads/' + sentThreadId + '/send', Object.assign(
    { method: 'POST' },
    sendRequestBody(fields)
  ));
  updateSendEnabled();
  let result = res;
  // Asked once, and only once: if the same send is refused again after the key was accepted,
  // that is a different problem and is reported as one rather than prompted for in a loop.
  let retried = false;
  if (!result.ok && await acceptedChangedSafetyNumber(result)) {
    retried = true;
    sendEl.disabled = true;
    result = await api('/api/threads/' + sentThreadId + '/send', Object.assign(
      { method: 'POST' },
      sendRequestBody(fields)
    ));
    updateSendEnabled();
  }
  // Declined, or the key would not be accepted. acceptedChangedSafetyNumber has already read
  // the body and said what happened, so there is nothing further to report and the response
  // cannot be read a second time anyway.
  const alreadyReported = !retried && result.status === 409;
  if (result.ok) {
    clearSendFailure();
    clearDraft(sentThreadId);
    if (replyTo && replyTo.threadId === sentThreadId) clearReply();
    // Only blank the box if they're still looking at the thread they sent from
    if (activeThreadId === sentThreadId) bodyEl.value = '';
    // The queue is not per-thread, so it clears either way -- leaving a picture
    // attached after switching conversations is how you send it to the wrong person.
    clearAttachments();
    autoGrow();
    await loadMessages();
    await loadThreads();
  } else if (!alreadyReported) {
    await reportSendFailure(result);
  }
});

let socketLive = false;

/*
 * ⚠ A socket can die without the page hearing of it. A laptop that slept, a phone that changed
 * networks or dozed off its VPN: the far end is gone, no close ever arrives, and the page goes
 * on saying "live" and polling every 30 seconds -- so the list on screen was whatever it was
 * when the pushes stopped, and coming back to the window showed the older rows until the next
 * slow poll brought the new ones in. The phone now says it is there with every ping pass
 * (DesktopSyncServer, every 30 s); a socket silent for longer than [SOCKET_SILENT_MS] is
 * treated as gone and replaced.
 */
const SOCKET_SILENT_MS = 75000;
let socket = null;
let lastHeardAt = 0;
let reconnectTimer = null;

function connectSocket() {
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  // The cookie proves who this is; the address carries nothing secret.
  clearTimeout(reconnectTimer);
  reconnectTimer = null;
  const ws = new WebSocket(proto + '//' + location.host + '/');
  socket = ws;

  ws.addEventListener('open', () => {
    if (socket !== ws) return;
    socketLive = true;
    lastHeardAt = Date.now();
    statusEl.textContent = 'live';
    statusEl.classList.add('live');
    // Whatever changed while there was no socket was pushed to nobody.
    refresh();
  });

  // MUST catch: loadThreads/loadMessages reject if the phone is briefly
  // unreachable, and an uncaught rejection inside an async listener is silent —
  // which made pushes look like they were being ignored entirely.
  ws.addEventListener('message', e => {
    if (socket !== ws) return;
    lastHeardAt = Date.now();
    // The phone saying it is still there is not news.
    if (typeof e.data === 'string' && e.data.indexOf('"alive"') >= 0) return;
    refresh();
  });

  ws.addEventListener('close', () => {
    // A socket already replaced (see restartSocket) has nothing left to do.
    if (socket !== ws) return;
    socketLive = false;
    statusEl.textContent = 'reconnecting…';
    statusEl.classList.remove('live');
    reconnectTimer = setTimeout(connectSocket, 3000);
  });

  ws.addEventListener('error', () => ws.close());
}

/** Drops the socket, live or not, and opens a fresh one; the fresh one's open refreshes. */
function restartSocket() {
  const old = socket;
  socket = null;
  socketLive = false;
  if (old) { try { old.close(); } catch { /* already gone */ } }
  connectSocket();
}

/** Pull the latest view. Safe to call any time; no-ops the message pane if nothing is open. */
async function refresh() {
  lastRefreshAt = Date.now();
  try {
    await loadThreads();
    await loadMessages();
    // If a new message landed in the thread we're already looking at, clear it on
    // the phone too — but only when there's actually something unread, so we're not
    // firing a write + notification update every poll tick.
    if (activeThreadId !== null) {
      const open = lastThreads.find(t => t.id === activeThreadId);
      if (open && open.unread) {
        await markThreadRead(activeThreadId);
        await loadThreads();
      }
    }
  } catch (e) {
    // Never let a transient fetch error kill the refresh loop
    console.warn('refresh failed', e);
  }
}

let sessionStarted = false;
sessionReady.then(() => {
  sessionStarted = true;
  loadThreads();
  loadSims();
  connectSocket();
});

// Belt-and-braces polling alongside the WebSocket. The socket makes updates
// near-instant when it's healthy, but it can go quiet after laptop sleep, a
// network switch, or a dropped push — polling guarantees the view still catches
// up on its own without a manual reload.
//
// Every five seconds only while the socket is down. While it is up, pushes do the work and the
// poll is a slow check that it has not gone quiet; while the tab is hidden nobody is looking,
// so nothing is polled at all, and coming back to it catches up at once. Each poll wakes the
// phone's radio, so a tab left open on a desk all day was a steady drain on its battery.
let lastRefreshAt = 0;
let lastTickAt = Date.now();
setInterval(() => {
  const now = Date.now();
  // Ticks this far apart while the page is showing mean the computer slept in between.
  const slept = now - lastTickAt > 20000;
  lastTickAt = now;
  if (document.hidden) return;
  // After a sleep, or a socket gone quiet, the socket is not trusted: a fresh one, and a fresh
  // look, rather than up to 30 s of the list as it stood before.
  if (socket && (slept || (socketLive && now - lastHeardAt > SOCKET_SILENT_MS))) {
    restartSocket();
    refresh();
    return;
  }
  if (now - lastRefreshAt < (socketLive ? 30000 : 4500)) return;
  refresh();
}, 5000);

// Coming back to the window, or the network coming back, is when someone looks: the list they
// see first should be the phone's list now. The answer is a few bytes when nothing changed.
function refreshOnReturn() {
  if (!sessionStarted || document.hidden || Date.now() - lastRefreshAt < 1000) return;
  refresh();
}
window.addEventListener('focus', refreshOnReturn);
window.addEventListener('pageshow', refreshOnReturn);
window.addEventListener('online', () => {
  if (!sessionStarted) return;
  if (socket) restartSocket();
  refreshOnReturn();
});
document.addEventListener('visibilitychange', () => {
  if (!document.hidden) refresh();
});

/*
 * Offer to set Signal up, but only while it is not.
 *
 * Pairing means a link about 140 characters long, two thirds of it a hex certificate
 * fingerprint, and the alternative is typing it into an e-ink phone. Here it is a paste on
 * the same machine that printed it. Once paired this disappears and does not come back.
 */
async function refreshSignalSetup() {
  try {
    const state = await api('/api/signal/state').then(r => r.json());
    signalSetupEl.hidden = !!state.configured;
  } catch {
    // Offline is not the moment to ask someone to set something up.
    signalSetupEl.hidden = true;
  }
}

// ⚠ A listener for the bridge's pairing field sat here after the field itself went with
// the bridge (db2bad263). The name no longer existed, so the script threw at this line on
// every load -- and everything after it never ran, which included asking a browser with no
// token for the pairing code. Desktop Sync could only be opened by its full link.
// After the session, like the first loads: a browser trading the old shared token must not
// be asked anything with it first, or the refusal would clear it before the trade.
sessionReady.then(refreshSignalSetup);

/*
 * With no token, ask for the six digits the phone is showing rather than a long link.
 * Everything bounding the code is on the phone; here it is one field and one attempt at a
 * time.
 */
function showPairCodePrompt(reason) {
  document.body.innerHTML =
    '<div id="pairGate">' +
    '  <h1>Messaging</h1>' +
    '  <p>' + (reason || 'Open Settings &rarr; Desktop Sync &rarr; Show link on your phone, and enter the code it shows.') + '</p>' +
    '  <input type="text" id="pairCode" inputmode="numeric" autocomplete="off" placeholder="000 000" maxlength="7">' +
    '  <button type="button" id="pairGo">Connect</button>' +
    '  <p id="pairErr" hidden></p>' +
    '</div>';
  const field = document.getElementById('pairCode');
  const err = document.getElementById('pairErr');
  const button = document.getElementById('pairGo');
  const go = async () => {
    const code = field.value.replace(/\D/g, '');
    if (code.length !== 6) return;
    button.disabled = true;
    err.hidden = true;
    try {
      const res = await fetch('/api/pair-code', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json; charset=utf-8',
          // Proves the request came from this page. A page on another origin cannot set a
          // custom header without a CORS preflight, which the relay does not answer -- so
          // it cannot spend this phone's pairing attempts from a tab the user happens to
          // have open somewhere else.
          'X-Kotozute-Pairing': '1'
        },
        body: JSON.stringify({ body: code })
      });
      if (res.ok) {
        const { token: t } = await res.json();
        rememberToken(t);
        location.reload();
        return;
      }
      const detail = await res.json().then(j => j && j.error).catch(() => null);
      err.textContent = detail || 'that code did not work';
      err.hidden = false;
    } catch {
      err.textContent = 'could not reach the phone';
      err.hidden = false;
    } finally {
      button.disabled = false;
    }
  };
  button.addEventListener('click', go);
  field.addEventListener('keydown', e => { if (e.key === 'Enter') go(); });
  field.focus();
}

if (!token) showPairCodePrompt();
