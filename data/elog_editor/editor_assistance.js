/** Code assistance UI. Java supplies symbols and locations; text changes require an explicit choice. */
var elogAssistVersion = 0;
var elogAssistSequence = 0;
var elogAssistPending = null;
var elogAssistPopup = null;
var elogAssistResponse = null;
var elogAssistSelected = 0;
var elogAssistKeys = null;
var elogAssistInputTimer = null;
var elogAssistHoverTimer = null;
var elogAssistHoverOffset = -1;

function elogAssistanceSetup() {
    cm.addKeyMap({
        'Ctrl-Space': function () { elogRequestAssistance('complete'); },
        'Ctrl-B': function () { elogRequestAssistance('definition'); },
        'Ctrl-Q': function () { elogRequestAssistance('hover'); },
        'Alt-F7': function () { elogRequestAssistance('usages'); }
    });
    cm.on('changes', function () {
        elogAssistVersion++;
        if (!elogAssistRefilter()) elogDismissAssistance();
    });
    cm.on('cursorActivity', function () {
        if (!elogAssistRefilter()) elogDismissAssistance();
    });
    cm.on('scroll', elogDismissAssistance);
    cm.on('blur', function () {
        setTimeout(function () {
            if (!cm.hasFocus()) elogDismissAssistance();
        }, 100);
    });
    cm.on('inputRead', function (editor, change) {
        if (elogReadOnly || change.origin === 'paste') return;
        if (elogAssistInputTimer) clearTimeout(elogAssistInputTimer);
        var line = cm.getLine(cm.getCursor().line).slice(0, cm.getCursor().ch);
        if (!/[.\p{L}_$][\p{L}\p{M}\p{N}_$]*$/u.test(line)) return;
        var word = line.match(/[\p{L}\p{M}\p{N}_$]+$/u);
        if (!line.endsWith('.') && (!word || word[0].length < 2)) return;
        elogAssistInputTimer = setTimeout(function () {
            elogAssistInputTimer = null;
            // A completion popup that followed the typing already shows the narrowed list.
            if (elogAssistPopup && elogAssistResponse && elogAssistResponse.kind === 'complete') return;
            elogRequestAssistance('complete', null, true);
        }, 200);
    });
    var wrapper = cm.getWrapperElement();
    wrapper.addEventListener('mousemove', function (event) {
        if (elogAssistPopup && elogAssistResponse.kind !== 'hover') return;
        if (!event.target.closest('.CodeMirror-code')) return;
        var position = cm.coordsChar({ left: event.clientX, top: event.clientY }, 'window');
        var offset = cm.indexFromPos(position);
        if (offset === elogAssistHoverOffset) return;
        elogAssistHoverOffset = offset;
        if (elogAssistHoverTimer) clearTimeout(elogAssistHoverTimer);
        elogAssistHoverTimer = setTimeout(function () {
            elogAssistHoverTimer = null;
            elogRequestAssistance('hover', offset, true);
        }, 450);
    });
    wrapper.addEventListener('mouseleave', function (event) {
        if (elogAssistHoverTimer) clearTimeout(elogAssistHoverTimer);
        elogAssistHoverTimer = null;
        elogAssistHoverOffset = -1;
        if (elogAssistPending && elogAssistPending.kind === 'hover'
                && (!elogAssistPopup || !elogAssistPopup.contains(event.relatedTarget))) elogDismissAssistance();
    });
    wrapper.addEventListener('click', function (event) {
        if (!event.ctrlKey || event.button !== 0) return;
        var position = cm.coordsChar({ left: event.clientX, top: event.clientY }, 'window');
        elogRequestAssistance('definition', cm.indexFromPos(position));
    });
    window.addEventListener('resize', elogDismissAssistance);
}

function elogRequestAssistance(kind, offset, automatic) {
    if (kind === 'complete' && elogReadOnly) return;
    elogDismissAssistance();
    if (offset === null || offset === undefined) offset = cm.indexFromPos(cm.getCursor('head'));
    elogAssistPending = {
        id: ++elogAssistSequence,
        kind: kind,
        offset: offset,
        version: elogAssistVersion,
        automatic: !!automatic
    };
    post({
        type: 'assist',
        id: elogAssistPending.id,
        kind: kind,
        offset: offset,
        version: elogAssistVersion
    });
}

function elogDismissAssistance() {
    if (elogAssistInputTimer) clearTimeout(elogAssistInputTimer);
    if (elogAssistHoverTimer) clearTimeout(elogAssistHoverTimer);
    elogAssistInputTimer = null;
    elogAssistHoverTimer = null;
    elogAssistPending = null;
    elogAssistResponse = null;
    if (elogAssistPopup) elogAssistPopup.remove();
    elogAssistPopup = null;
    if (elogAssistKeys) cm.removeKeyMap(elogAssistKeys);
    elogAssistKeys = null;
}

function elogShowAssistance(response) {
    var pending = elogAssistPending;
    if (!pending || pending.id !== response.id || response.version !== elogAssistVersion) return;
    if (response.kind === 'definition' && response.items.length === 1) {
        post({ type: 'assistNavigate', id: response.id, index: 0 });
        elogDismissAssistance();
        return;
    }
    if (pending.automatic && !response.items.length) return;
    if (elogAssistPopup) elogAssistPopup.remove();
    elogAssistResponse = response;
    elogAssistSelected = 0;
    var popup = document.createElement('div');
    popup.className = 'elog-assistance';
    popup.setAttribute('role', 'dialog');
    popup.setAttribute('aria-label', response.kind === 'complete' ? 'Code completion' : 'Code assistance');
    popup.addEventListener('mousedown', function (event) { event.preventDefault(); });
    elogAssistPopup = popup;

    var heading = document.createElement('div');
    heading.className = 'elog-assistance-heading';
    var titles = { complete: 'Complete code', definition: 'Go to definition', hover: 'Quick information', usages: 'Find usages' };
    heading.textContent = titles[response.kind] || 'Code assistance';
    popup.appendChild(heading);

    var list = document.createElement('div');
    list.className = 'elog-assistance-list';
    list.setAttribute('role', 'listbox');
    popup.appendChild(list);
    var detail = document.createElement('div');
    detail.className = 'elog-assistance-detail';
    popup.appendChild(detail);
    if (response.kind === 'complete') {
        // The full answer is kept so typing inside the word narrows the list without another request.
        response.allItems = response.items;
        response.prefix = cm.getRange(cm.posFromIndex(response.from), cm.posFromIndex(response.to));
    }
    elogRenderAssistanceItems();
    if (response.message) {
        var message = document.createElement('div');
        message.className = 'elog-assistance-message';
        message.textContent = response.message;
        popup.appendChild(message);
    }
    document.body.appendChild(popup);
    var position = cm.charCoords(cm.posFromIndex(pending.offset), 'window');
    popup.style.left = Math.max(8, Math.min(position.left, window.innerWidth - popup.offsetWidth - 8)) + 'px';
    var top = position.bottom + 3;
    if (top + popup.offsetHeight > window.innerHeight - 8) top = position.top - popup.offsetHeight - 3;
    popup.style.top = Math.max(8, top) + 'px';
    elogSelectAssistance(0);
    elogAssistKeys = {
        'Up': function () { elogSelectAssistance(elogAssistSelected - 1); },
        'Down': function () { elogSelectAssistance(elogAssistSelected + 1); },
        'Enter': function () { elogAcceptAssistance(elogAssistSelected); },
        'Esc': elogDismissAssistance
    };
    if (response.kind === 'complete') elogAssistKeys.Tab = function () { elogAcceptAssistance(elogAssistSelected); };
    if (response.kind === 'hover' && pending.automatic) elogAssistKeys = { 'Esc': elogDismissAssistance };
    cm.addKeyMap(elogAssistKeys);
}

/** Fill the popup's list from the response's current items; the detail line shows the first item. */
function elogRenderAssistanceItems() {
    var list = elogAssistPopup.querySelector('.elog-assistance-list');
    while (list.firstChild) list.removeChild(list.firstChild);
    elogAssistResponse.items.forEach(function (item, index) {
        var row = document.createElement('div');
        row.className = 'elog-assistance-item';
        row.setAttribute('role', 'option');
        row.textContent = item.label;
        row.title = item.detail;
        row.addEventListener('mouseenter', function () { elogSelectAssistance(index); });
        row.addEventListener('click', function () { elogAcceptAssistance(index); });
        list.appendChild(row);
    });
    elogAssistPopup.querySelector('.elog-assistance-detail').textContent =
        elogAssistResponse.items.length ? elogAssistResponse.items[0].detail : '';
}

/**
 * A completion popup follows typing inside its word, as in IDEA: the list narrows to the text
 * between the word start and the caret, case-insensitively, and the accepted range grows with it.
 * Returns false when the popup must close: no completion popup, a selection, the caret left the
 * word's line or start, a non-word character was typed, or nothing matches any more.
 */
function elogAssistRefilter() {
    if (!elogAssistPopup || !elogAssistResponse || elogAssistResponse.kind !== 'complete') return false;
    var from = cm.posFromIndex(elogAssistResponse.from);
    var head = cm.getCursor('head');
    if (cm.somethingSelected() || head.line !== from.line || head.ch < from.ch) return false;
    var prefix = cm.getRange(from, head);
    if (!/^[\p{L}\p{M}\p{N}_$]*$/u.test(prefix)) return false;
    var lower = prefix.toLowerCase();
    var items = elogAssistResponse.allItems.filter(function (item) {
        return item.label.toLowerCase().indexOf(lower) === 0;
    });
    if (!items.length) return false;
    elogAssistResponse.to = cm.indexFromPos(head);
    elogAssistResponse.version = elogAssistVersion;
    if (prefix === elogAssistResponse.prefix) return true;
    elogAssistResponse.prefix = prefix;
    elogAssistResponse.items = items;
    elogRenderAssistanceItems();
    elogSelectAssistance(0);
    return true;
}

function elogSelectAssistance(index) {
    if (!elogAssistPopup || !elogAssistResponse.items.length) return;
    var items = elogAssistPopup.querySelectorAll('.elog-assistance-item');
    elogAssistSelected = (index + items.length) % items.length;
    items.forEach(function (item, current) {
        item.classList.toggle('selected', current === elogAssistSelected);
        item.setAttribute('aria-selected', current === elogAssistSelected ? 'true' : 'false');
    });
    items[elogAssistSelected].scrollIntoView({ block: 'nearest' });
    elogAssistPopup.querySelector('.elog-assistance-detail').textContent =
        elogAssistResponse.items[elogAssistSelected].detail;
}

function elogAcceptAssistance(index) {
    var response = elogAssistResponse;
    if (!response || !elogAssistPending || response.version !== elogAssistVersion) return;
    var item = response.items[index];
    if (!item) { elogDismissAssistance(); return; }
    if (response.kind === 'complete') {
        if (elogReadOnly) { elogDismissAssistance(); return; }
        var from = cm.posFromIndex(response.from);
        var to = cm.posFromIndex(response.to);
        elogDismissAssistance();
        cm.replaceRange(item.insertText, from, to, '+input');
        cm.focus();
    } else if (item.canNavigate) {
        post({ type: 'assistNavigate', id: response.id, index: index });
        elogDismissAssistance();
    }
}

function elogSelectSourceRange(range) {
    elogDismissAssistance();
    cm.setSelection(cm.posFromIndex(range.from), cm.posFromIndex(range.to));
    cm.scrollIntoView({ from: cm.posFromIndex(range.from), to: cm.posFromIndex(range.to) }, 40);
    cm.focus();
}
