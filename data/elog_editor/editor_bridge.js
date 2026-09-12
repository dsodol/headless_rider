/**
 * Bridge between CodeMirror 5 and ElogEditorFrame (DS_WebView2).
 *
 * JS -> Java: chrome.webview.postMessage(JSON string) with a "type" field.
 * Java -> JS: executeScript() calling the elog* functions below. Arguments are
 * JSON object literals; return values are JSON-encoded by WebView2.
 *
 * The document of record lives in Java: every change posts the full text,
 * so Java never has to ask the browser for content.
 */

var cm = null;
var elogRanges = [];          // syntax ranges [start, end] from the Java analysis, for extend selection
var elogPairs = {};           // bracket offset -> matching bracket offset
var elogSpanMarks = [];       // active token marks
var elogBracketMarks = [];    // active bracket outline marks
var elogHighlightedLine = -1; // 0-based guided-reading row, -1 when none
var elogSelectionHistory = [];
var elogExtendedSelection = null;
var elogReadOnly = false;
var elogIndentWidth = 4;
var elogScrollTimer = null;

var OPENING = '([{⟪«';
var CLOSING = ')]}⟫»';

function post(message) {
    chrome.webview.postMessage(JSON.stringify(message));
}

function setupElogEditor() {
    cm = CodeMirror(document.getElementById('editor'), {
        value: '',
        lineNumbers: true,
        lineWrapping: false,
        indentUnit: 4,
        tabSize: 4,
        indentWithTabs: false,
        undoDepth: 1000,
        dragDrop: false,
        spellcheck: false,
        autofocus: false,
        viewportMargin: 20,
        extraKeys: {
            'Ctrl-D': function () { elogAction('duplicate'); },
            'Ctrl-Y': function () { elogAction('deleteLine'); },
            'Shift-Alt-Up': function () { elogAction('moveUp'); },
            'Shift-Alt-Down': function () { elogAction('moveDown'); },
            'Tab': function () { elogAction('indent'); },
            'Shift-Tab': function () { elogAction('unindent'); },
            'Ctrl-/': function () { elogAction('lineComment'); },
            'Shift-Ctrl-/': function () { elogAction('blockComment'); },
            'Shift-Ctrl-J': function () { elogAction('joinLines'); },
            'Enter': function () { elogAction('enter'); },
            'Shift-Enter': function () { elogAction('newLine'); },
            'Ctrl-Alt-Enter': function () { elogAction('newLineBefore'); },
            'Ctrl-W': function () { elogAction('extend'); },
            'Shift-Ctrl-W': function () { elogAction('shrink'); },
            'Shift-Ctrl-M': function () { elogAction('matchBracket'); },
            'Ctrl-Z': function () { elogAction('undo'); },
            'Shift-Ctrl-Z': function () { elogAction('redo'); },
            'Ctrl-G': function () { post({ type: 'key', name: 'goLine' }); },
            'Ctrl-F4': function () { post({ type: 'key', name: 'close' }); },
            'Ctrl-S': function () { post({ type: 'key', name: 'save' }); },
            'Ctrl-F': function () { post({ type: 'key', name: 'find' }); },
            'Ctrl-R': function () { post({ type: 'key', name: 'replace' }); },
            'F3': function () { post({ type: 'key', name: 'findNext' }); },
            'Shift-F3': function () { post({ type: 'key', name: 'findPrevious' }); },
            'Alt-Left': function () { post({ type: 'key', name: 'previousTab' }); },
            'Alt-Right': function () { post({ type: 'key', name: 'nextTab' }); }
        }
    });

    cm.addKeyMap(elogBracketKeys());

    cm.on('changes', function () {
        elogClearHighlight();
        elogSelectionHistory = [];
        elogExtendedSelection = null;
        postChange();
    });
    cm.on('cursorActivity', function () {
        postCursor();
        elogOutlineBrackets();
    });
    cm.on('scroll', function () {
        if (elogScrollTimer) clearTimeout(elogScrollTimer);
        elogScrollTimer = setTimeout(postScroll, 150);
    });
    cm.on('focus', function () { post({ type: 'focus', focused: true }); });
    cm.on('blur', function () { post({ type: 'focus', focused: false }); });
    cm.getWrapperElement().addEventListener('contextmenu', function (event) {
        event.preventDefault();
        post({ type: 'contextmenu' });
    });
    elogAssistanceSetup();
    post({ type: 'ready' });
}

// =========================================================================
// JS -> Java notifications
// =========================================================================

function postChange() {
    var history = cm.historySize();
    post({ type: 'change', text: cm.getValue(), undo: history.undo > 0, redo: history.redo > 0 });
}

function postCursor() {
    var head = cm.getCursor('head');
    var from = cm.getCursor('from');
    var to = cm.getCursor('to');
    post({
        type: 'cursor',
        caret: cm.indexFromPos(head),
        line: head.line,
        column: head.ch,
        from: cm.indexFromPos(from),
        to: cm.indexFromPos(to)
    });
}

function postScroll() {
    elogScrollTimer = null;
    var info = cm.getScrollInfo();
    post({ type: 'scroll', top: cm.lineAtHeight(info.top, 'local') });
}

// =========================================================================
// Java -> JS: document and options
// =========================================================================

/** Snapshot the current browser document and caret for the native source view. */
function elogGetSource() {
    return { text: cm.getValue(), caret: cm.indexFromPos(cm.getCursor('head')) };
}

/** Replace the whole document. keepView preserves cursor and scroll (disk reload). */
function elogSetContent(request) {
    var cursor = cm.getCursor('head');
    var anchor = cm.getCursor('anchor');
    var scroll = cm.getScrollInfo();
    cm.operation(function () {
        cm.setValue(request.text);
        cm.clearHistory();
        if (request.keepView) {
            cm.setSelection(clampPos(anchor), clampPos(cursor), { scroll: false });
            cm.scrollTo(scroll.left, scroll.top);
        } else {
            var pos = cm.posFromIndex(Math.max(0, Math.min(request.caret || 0, cm.getValue().length)));
            cm.setCursor(pos, null, { scroll: false });
            var top = Math.max(0, Math.min(request.top || 0, cm.lineCount() - 1));
            cm.scrollTo(null, cm.heightAtLine(top, 'local'));
        }
    });
    postChange();
    postCursor();
}

function clampPos(pos) {
    var last = cm.lineCount() - 1;
    if (pos.line > last) return { line: last, ch: cm.getLine(last).length };
    return { line: pos.line, ch: Math.min(pos.ch, cm.getLine(pos.line).length) };
}

function elogSetOptions(options) {
    var root = document.documentElement.style;
    if (options.fontFamily) root.setProperty('--elog-font', options.fontFamily);
    if (options.fontSize) root.setProperty('--elog-font-size', options.fontSize + 'pt');
    if (options.ligatures !== undefined) {
        root.setProperty('--elog-ligatures', options.ligatures ? 'contextual' : 'none');
    }
    if (options.lineHeightPercent !== undefined) root.setProperty('--elog-line-height', options.lineHeightPercent + '%');
    if (options.colors) {
        for (var name in options.colors) root.setProperty('--elog-' + name, options.colors[name]);
    }
    if (options.tabWidth) {
        elogIndentWidth = options.tabWidth;
        cm.setOption('tabSize', options.tabWidth);
        cm.setOption('indentUnit', options.tabWidth);
    }
    if (options.readOnly !== undefined) {
        elogReadOnly = options.readOnly;
        cm.setOption('readOnly', options.readOnly);
    }
    cm.refresh();
}

function elogFocus() {
    cm.focus();
}

function elogInsert(request) {
    if (elogReadOnly) return;
    cm.replaceSelection(request.text);
    cm.focus();
}

function elogGoTo(request) {
    var line = Math.max(0, Math.min(request.line, cm.lineCount() - 1));
    var ch = Math.max(0, Math.min(request.column, cm.getLine(line).length));
    cm.setCursor({ line: line, ch: ch });
    cm.scrollIntoView(null, 60);
    cm.focus();
}

/** Delete a text range by offsets, used by the Java-side Cut. */
function elogDeleteRange(request) {
    if (elogReadOnly) return;
    cm.replaceRange('', cm.posFromIndex(request.from), cm.posFromIndex(request.to));
}

// =========================================================================
// Java -> JS: analysis results
// =========================================================================

function elogApplyAnalysis(analysis) {
    elogRanges = analysis.ranges || [];
    elogPairs = analysis.pairs || {};
    cm.operation(function () {
        for (var i = 0; i < elogSpanMarks.length; i++) elogSpanMarks[i].clear();
        elogSpanMarks = [];
        var spans = analysis.spans || [];
        for (var s = 0; s < spans.length; s++) {
            var span = spans[s];
            elogSpanMarks.push(cm.markText(cm.posFromIndex(span[0]), cm.posFromIndex(span[1]),
                { className: 'cm-elog-' + span[2] }));
        }
    });
    elogOutlineBrackets();
}

function elogOutlineBrackets() {
    for (var i = 0; i < elogBracketMarks.length; i++) elogBracketMarks[i].clear();
    elogBracketMarks = [];
    if (!cm.somethingSelected()) {
        var caret = cm.indexFromPos(cm.getCursor());
        var position = caret;
        var other = elogPairs[caret];
        if (other === undefined && caret > 0) {
            position = caret - 1;
            other = elogPairs[position];
        }
        if (other !== undefined) {
            elogBracketMarks.push(markOffset(position));
            elogBracketMarks.push(markOffset(other));
        }
    }
}

function markOffset(offset) {
    return cm.markText(cm.posFromIndex(offset), cm.posFromIndex(offset + 1), { className: 'cm-elog-bracket-match' });
}

// =========================================================================
// Java -> JS: guided reading highlight
// =========================================================================

function elogHighlightRow(request) {
    elogClearHighlight();
    if (request.row === null || request.row === undefined) return;
    var line = request.row - 1;
    if (line < 0 || line >= cm.lineCount()) return;
    elogHighlightedLine = line;
    cm.addLineClass(line, 'wrap', 'elog-mcp-row');
    if (request.reveal) {
        var info = cm.getScrollInfo();
        var y = cm.heightAtLine(line, 'local');
        if (y < info.top || y + cm.defaultTextHeight() > info.top + info.clientHeight) {
            cm.scrollTo(null, cm.heightAtLine(Math.max(0, line - 2), 'local'));
        }
    }
}

function elogClearHighlight() {
    if (elogHighlightedLine < 0) return;
    if (elogHighlightedLine < cm.lineCount()) cm.removeLineClass(elogHighlightedLine, 'wrap', 'elog-mcp-row');
    elogHighlightedLine = -1;
}

// =========================================================================
// Java -> JS: find and replace (driven by the Java find bar)
// =========================================================================

/** Move the caret and scroll position, used when a pinned frame is restored. */
function elogSetView(request) {
    var pos = cm.posFromIndex(Math.max(0, Math.min(request.caret || 0, cm.getValue().length)));
    cm.setCursor(pos, null, { scroll: false });
    var top = Math.max(0, Math.min(request.top || 0, cm.lineCount() - 1));
    cm.scrollTo(null, cm.heightAtLine(top, 'local'));
}

function elogFind(request) {
    if (!request.query) return { found: false, wrapped: false };
    var from;
    if (request.fromAnchor) from = cm.posFromIndex(Math.max(0, Math.min(request.anchor || 0, cm.getValue().length)));
    else from = request.backwards ? cm.getCursor('from') : cm.getCursor('to');
    var caseFold = !request.matchCase;
    var cursor = cm.getSearchCursor(request.query, from, { caseFold: caseFold });
    var wrapped = false;
    var found = cursor.find(request.backwards);
    if (!found) {
        var edge = request.backwards ? { line: cm.lineCount() - 1, ch: cm.getLine(cm.lineCount() - 1).length } : { line: 0, ch: 0 };
        cursor = cm.getSearchCursor(request.query, edge, { caseFold: caseFold });
        found = cursor.find(request.backwards);
        wrapped = found;
    }
    if (!found) return { found: false, wrapped: false };
    cm.setSelection(cursor.from(), cursor.to());
    cm.scrollIntoView({ from: cursor.from(), to: cursor.to() }, 60);
    return { found: true, wrapped: wrapped };
}

function elogReplaceOne(request) {
    if (elogReadOnly || !request.query) return { found: false, wrapped: false };
    var selected = cm.getSelection();
    var matches = request.matchCase ? selected === request.query
        : selected.toLowerCase() === request.query.toLowerCase();
    if (!matches) {
        var result = elogFind({ query: request.query, matchCase: request.matchCase, backwards: false, fromAnchor: false });
        if (!result.found) return result;
    }
    cm.replaceSelection(request.replacement, 'end');
    return elogFind({ query: request.query, matchCase: request.matchCase, backwards: false, fromAnchor: false });
}

function elogReplaceAll(request) {
    if (elogReadOnly || !request.query) return { count: 0 };
    var count = 0;
    var caret = cm.indexFromPos(cm.getCursor());
    cm.operation(function () {
        var cursor = cm.getSearchCursor(request.query, { line: 0, ch: 0 }, { caseFold: !request.matchCase });
        while (cursor.findNext()) {
            cursor.replace(request.replacement);
            count++;
        }
    });
    cm.setCursor(cm.posFromIndex(Math.min(caret, cm.getValue().length)));
    return { count: count };
}

// =========================================================================
// Bracket completion (IDEA-like), with the Elog sentence terminator
// =========================================================================

/**
 * Character bindings: an opener inserts its pair or wraps the selection, a closer or ';' already
 * ahead is stepped over, Backspace inside an empty pair removes both. Each handler returns
 * CodeMirror.Pass when it does not apply, so the character is inserted as typed.
 */
function elogBracketKeys() {
    var keys = { 'Backspace': backspacePair };
    for (var i = 0; i < OPENING.length; i++) {
        keys["'" + OPENING.charAt(i) + "'"] = openerTyped(OPENING.charAt(i), CLOSING.charAt(i));
        keys["'" + CLOSING.charAt(i) + "'"] = closerTyped(CLOSING.charAt(i));
    }
    keys["';'"] = closerTyped(';');
    return keys;
}

function openerTyped(open, close) {
    return function () {
        if (elogReadOnly) return CodeMirror.Pass;
        if (cm.somethingSelected()) {
            var from = cm.getCursor('from');
            var selected = cm.getSelection();
            cm.operation(function () {
                cm.replaceSelection(open + selected + close, 'around', '+input');
                var start = cm.indexFromPos(from) + 1;
                cm.setSelection(cm.posFromIndex(start), cm.posFromIndex(start + selected.length));
            });
            return;
        }
        var cursor = cm.getCursor();
        var line = cm.getLine(cursor.line);
        var next = line.charAt(cursor.ch);
        if (next !== '' && !/\s/.test(next) && CLOSING.indexOf(next) < 0 && next !== ';' && next !== ',') return CodeMirror.Pass;
        var context = elogContextAt(cm.indexFromPos(cursor));
        if (context.inComment || context.inString) return CodeMirror.Pass;
        // A sentence ends with ';' at top level and inside every bracket group; call arguments do not.
        var endsSentence = /^\s*$/.test(line.substring(cursor.ch)) && (context.bracket === null || !context.bracket.call);
        cm.operation(function () {
            cm.replaceRange(open + close + (endsSentence ? ';' : ''), cursor, cursor, '+input');
            cm.setCursor({ line: cursor.line, ch: cursor.ch + 1 });
        });
    };
}

function closerTyped(close) {
    return function () {
        if (elogReadOnly || cm.somethingSelected()) return CodeMirror.Pass;
        var cursor = cm.getCursor();
        if (cm.getLine(cursor.line).charAt(cursor.ch) !== close) return CodeMirror.Pass;
        cm.setCursor({ line: cursor.line, ch: cursor.ch + 1 });
    };
}

function backspacePair() {
    if (elogReadOnly || cm.somethingSelected()) return CodeMirror.Pass;
    var cursor = cm.getCursor();
    if (cursor.ch === 0) return CodeMirror.Pass;
    var line = cm.getLine(cursor.line);
    var index = OPENING.indexOf(line.charAt(cursor.ch - 1));
    if (index < 0 || line.charAt(cursor.ch) !== CLOSING.charAt(index)) return CodeMirror.Pass;
    cm.replaceRange('', { line: cursor.line, ch: cursor.ch - 1 }, { line: cursor.line, ch: cursor.ch + 1 }, '+delete');
}

/**
 * Lexical context of an offset, following the Astra lexer: line, block and backtick comments,
 * double- and single-quoted strings ending at a line break, and the innermost open bracket before
 * the offset. A bracket is a call when its opener directly follows a name, number, string, package
 * root or closing bracket ('(' '[' '⟪' only); otherwise it is a group containing sentences.
 */
function elogContextAt(offset) {
    var text = cm.getValue();
    var stack = [];
    var previous = 'none';
    var i = 0;
    while (i < offset) {
        var c = text.charAt(i);
        if (c === '/' && text.charAt(i + 1) === '/') {
            var eol = lineBreakFrom(text, i);
            if (eol >= offset) return { inComment: true, inString: false, bracket: null };
            i = eol;
            continue;
        }
        if (c === '/' && text.charAt(i + 1) === '*') {
            var close = text.indexOf('*/', i + 2);
            if (close < 0 || close + 2 > offset) return { inComment: true, inString: false, bracket: null };
            i = close + 2;
            continue;
        }
        if (c === '`') {
            var j = i + 1;
            while (j < text.length && text.charAt(j) !== '`' && !isLineBreak(text.charAt(j))) j++;
            if (j >= offset) return { inComment: true, inString: false, bracket: null };
            i = text.charAt(j) === '`' ? j + 1 : j;
            continue;
        }
        if (c === '"' || c === "'") {
            var k = i + 1;
            var terminated = false;
            while (k < text.length) {
                var d = text.charAt(k);
                if (isLineBreak(d)) break;
                if (d === '\\' && k + 1 < text.length && !isLineBreak(text.charAt(k + 1))) { k += 2; continue; }
                k++;
                if (d === c) { terminated = true; break; }
            }
            if (terminated ? k > offset : k >= offset) return { inComment: false, inString: true, bracket: null };
            i = k;
            previous = 'primary';
            continue;
        }
        if (/[\p{L}\p{M}\p{N}_$◆]/u.test(c)) {
            var m = i;
            while (m < text.length && /[\p{L}\p{M}\p{N}_$◆]/u.test(text.charAt(m))) m++;
            previous = c === '$' && text.substring(i, m) !== '$root' ? 'keyword' : 'primary';
            i = m;
            continue;
        }
        if (OPENING.indexOf(c) >= 0) {
            stack.push({ open: c, call: previous === 'primary' && c !== '{' && c !== '«' });
            previous = 'other';
        } else if (CLOSING.indexOf(c) >= 0) {
            if (stack.length) stack.pop();
            previous = 'primary';
        } else if (!/\s/.test(c)) {
            previous = 'other';
        }
        i++;
    }
    return { inComment: false, inString: false, bracket: stack.length ? stack[stack.length - 1] : null };
}

function isLineBreak(c) {
    return c === '\n' || c === '\r';
}

function lineBreakFrom(text, index) {
    while (index < text.length && !isLineBreak(text.charAt(index))) index++;
    return index;
}

// =========================================================================
// Editing actions (ported from ElogEditing)
// =========================================================================

function elogAction(name) {
    var editing = ['duplicate', 'deleteLine', 'moveUp', 'moveDown', 'indent', 'unindent', 'lineComment',
        'blockComment', 'joinLines', 'enter', 'newLine', 'newLineBefore', 'undo', 'redo', 'cut', 'paste'];
    if (elogReadOnly && editing.indexOf(name) >= 0) return;
    switch (name) {
        case 'undo': cm.undo(); break;
        case 'redo': cm.redo(); break;
        case 'selectAll': cm.execCommand('selectAll'); break;
        case 'duplicate': cm.operation(duplicate); break;
        case 'deleteLine': cm.operation(deleteLines); break;
        case 'moveUp': cm.operation(function () { moveLines(-1); }); break;
        case 'moveDown': cm.operation(function () { moveLines(1); }); break;
        case 'indent': cm.operation(function () { indent(false); }); break;
        case 'unindent': cm.operation(function () { indent(true); }); break;
        case 'lineComment': cm.operation(lineComment); break;
        case 'blockComment': cm.operation(blockComment); break;
        case 'joinLines': cm.operation(joinLines); break;
        case 'enter': cm.operation(function () { newLine(false, false); }); break;
        case 'newLine': cm.operation(function () { newLine(false, true); }); break;
        case 'newLineBefore': cm.operation(function () { newLine(true, false); }); break;
        case 'extend': extendSelection(); break;
        case 'shrink': shrinkSelection(); break;
        case 'matchBracket': matchingBracket(); break;
        default: return;
    }
    cm.focus();
}

function selectedLines() {
    var from = cm.getCursor('from');
    var to = cm.getCursor('to');
    var last = to.line;
    if (to.line > from.line && to.ch === 0) last = to.line - 1;
    return { first: from.line, last: last };
}

function lineRangeText(first, last) {
    return cm.getRange({ line: first, ch: 0 }, afterLine(last));
}

function afterLine(line) {
    return line + 1 < cm.lineCount() ? { line: line + 1, ch: 0 } : { line: line, ch: cm.getLine(line).length };
}

function duplicate() {
    if (cm.somethingSelected()) {
        var copy = cm.getSelection();
        var to = cm.getCursor('to');
        cm.replaceRange(copy, to, to);
        cm.setSelection(to, cm.posFromIndex(cm.indexFromPos(to) + copy.length));
        return;
    }
    var cursor = cm.getCursor();
    var lines = selectedLines();
    var value = lineRangeText(lines.first, lines.last);
    var end = afterLine(lines.last);
    if (lines.last === cm.lineCount() - 1) {
        cm.replaceRange('\n' + value, end, end);
        cm.setCursor({ line: cursor.line + 1, ch: cursor.ch });
    } else {
        cm.replaceRange(value, end, end);
        cm.setCursor({ line: cursor.line + 1, ch: cursor.ch });
    }
}

function deleteLines() {
    var lines = selectedLines();
    var start = { line: lines.first, ch: 0 };
    var end = afterLine(lines.last);
    if (lines.last === cm.lineCount() - 1 && lines.first > 0) {
        start = { line: lines.first - 1, ch: cm.getLine(lines.first - 1).length };
    }
    cm.replaceRange('', start, end);
    cm.setCursor(start);
}

function indentation(line) {
    var index = 0;
    while (index < line.length && (line.charAt(index) === ' ' || line.charAt(index) === '\t')) index++;
    return index;
}

function indent(remove) {
    var lines = selectedLines();
    var cursor = cm.getCursor();
    if (!remove && !cm.somethingSelected()) {
        var prefix = cm.getLine(cursor.line).substring(0, cursor.ch);
        var column = 0;
        for (var i = 0; i < prefix.length; i++) {
            column += prefix.charAt(i) === '\t' ? elogIndentWidth - column % elogIndentWidth : 1;
        }
        var spaces = ' '.repeat(elogIndentWidth - column % elogIndentWidth);
        cm.replaceRange(spaces, cursor, cursor);
        return;
    }
    var hadSelection = cm.somethingSelected();
    var removedOnCaretLine = 0;
    for (var line = lines.last; line >= lines.first; line--) {
        var value = cm.getLine(line);
        if (remove) {
            var count = value.charAt(0) === '\t' ? 1 : Math.min(elogIndentWidth, indentation(value));
            if (count > 0) cm.replaceRange('', { line: line, ch: 0 }, { line: line, ch: count });
            if (!hadSelection) removedOnCaretLine = Math.min(cursor.ch, count);
        } else {
            cm.replaceRange(' '.repeat(elogIndentWidth), { line: line, ch: 0 }, { line: line, ch: 0 });
        }
    }
    if (!hadSelection) cm.setCursor({ line: cursor.line, ch: Math.max(0, cursor.ch - removedOnCaretLine) });
    else cm.setSelection({ line: lines.first, ch: 0 }, afterLine(lines.last));
}

function moveLines(direction) {
    var block = selectedLines();
    var first = direction < 0 ? block.first - 1 : block.first;
    var last = direction < 0 ? block.last : block.last + 1;
    if (first < 0 || last >= cm.lineCount()) return;
    var hadSelection = cm.somethingSelected();
    var cursor = cm.getCursor();
    var contents = [];
    for (var line = first; line <= last; line++) contents.push(cm.getLine(line));
    if (direction < 0) contents.push(contents.shift());
    else contents.unshift(contents.pop());
    cm.replaceRange(contents.join('\n'), { line: first, ch: 0 }, { line: last, ch: cm.getLine(last).length });
    if (!hadSelection) cm.setCursor({ line: cursor.line + direction, ch: cursor.ch });
    else cm.setSelection({ line: block.first + direction, ch: 0 }, afterLine(block.last + direction));
}

function lineComment() {
    var lines = selectedLines();
    var hadSelection = cm.somethingSelected();
    var cursor = cm.getCursor();
    var remove = true;
    var hasText = false;
    for (var line = lines.first; line <= lines.last; line++) {
        var value = cm.getLine(line);
        if (value.trim() !== '') {
            hasText = true;
            if (value.substring(indentation(value)).indexOf('//') !== 0) remove = false;
        }
    }
    if (!hasText) remove = false;
    var caretShift = 0;
    for (var l = lines.last; l >= lines.first; l--) {
        var text = cm.getLine(l);
        if (text.trim() === '' && hasText && lines.first !== lines.last) continue;
        var at = indentation(text);
        var length = remove ? (text.substring(at).indexOf('// ') === 0 ? 3 : 2) : 0;
        var inserted = remove ? '' : '// ';
        cm.replaceRange(inserted, { line: l, ch: at }, { line: l, ch: at + length });
        if (!hadSelection && l === cursor.line && at <= cursor.ch) caretShift = inserted.length - length;
    }
    if (!hadSelection) cm.setCursor({ line: cursor.line, ch: Math.max(0, cursor.ch + caretShift) });
    else cm.setSelection({ line: lines.first, ch: 0 }, afterLine(lines.last));
}

function blockComment() {
    var from = cm.getCursor('from');
    var to = cm.getCursor('to');
    if (!cm.somethingSelected()) {
        from = { line: from.line, ch: 0 };
        to = { line: from.line, ch: cm.getLine(from.line).length };
    }
    var value = cm.getRange(from, to);
    var start = cm.indexFromPos(from);
    var text = cm.getValue();
    if (value.length >= 4 && value.indexOf('/*') === 0 && value.lastIndexOf('*/') === value.length - 2) {
        var inner = value.substring(2, value.length - 2);
        cm.replaceRange(inner, from, to);
        cm.setSelection(from, cm.posFromIndex(start + inner.length));
    } else if (start >= 2 && text.substring(start - 2, start) === '/*'
        && text.substring(start + value.length, start + value.length + 2) === '*/') {
        var outerFrom = cm.posFromIndex(start - 2);
        var outerTo = cm.posFromIndex(start + value.length + 2);
        cm.replaceRange(value, outerFrom, outerTo);
        cm.setSelection(outerFrom, cm.posFromIndex(start - 2 + value.length));
    } else {
        if (value.indexOf('*/') >= 0) {
            post({ type: 'error', title: 'Cannot wrap block comment',
                message: 'The selection contains a block-comment terminator. Use line comments for this selection.' });
            return;
        }
        cm.replaceRange('/*' + value + '*/', from, to);
        cm.setSelection(cm.posFromIndex(start + 2), cm.posFromIndex(start + 2 + value.length));
    }
}

function joinLines() {
    var lines = selectedLines();
    var last = lines.last === lines.first ? Math.min(lines.last + 1, cm.lineCount() - 1) : lines.last;
    if (last === lines.first) return;
    var firstText = cm.getLine(lines.first).replace(/\s+$/, '');
    var value = firstText;
    for (var line = lines.first + 1; line <= last; line++) {
        var part = cm.getLine(line).trim();
        if (value.length > 0 && part.length > 0) value += ' ';
        value += part;
    }
    cm.replaceRange(value, { line: lines.first, ch: 0 }, { line: last, ch: cm.getLine(last).length });
    cm.setCursor({ line: lines.first, ch: Math.min(firstText.length, value.length) });
}

function newLine(before, atEnd) {
    var from = cm.getCursor('from');
    var to = cm.getCursor('to');
    var head = cm.getCursor('head');
    var lineIndex = before || atEnd ? head.line : from.line;
    var value = cm.getLine(lineIndex);
    var indentText = value.substring(0, indentation(value));
    if (before) {
        cm.replaceRange(indentText + '\n', { line: lineIndex, ch: 0 }, { line: lineIndex, ch: 0 });
        cm.setCursor({ line: lineIndex, ch: indentText.length });
        return;
    }
    var at = atEnd ? { line: lineIndex, ch: value.length } : from;
    var end = atEnd ? at : to;
    var left = value.substring(0, at.ch).replace(/\s+$/, '');
    var extra = left.length > 0 && OPENING.indexOf(left.charAt(left.length - 1)) >= 0 ? ' '.repeat(elogIndentWidth) : '';
    var inserted = '\n' + indentText + extra;
    var cursorIndex = cm.indexFromPos(at) + inserted.length;
    var nextChar = cm.getRange(end, cm.posFromIndex(cm.indexFromPos(end) + 1));
    if (!atEnd && extra !== '' && nextChar.length === 1 && CLOSING.indexOf(nextChar) >= 0) {
        inserted += '\n' + indentText;
    }
    cm.replaceRange(inserted, at, end);
    cm.setCursor(cm.posFromIndex(cursorIndex));
}

function selectionKey() {
    return cm.indexFromPos(cm.getCursor('anchor')) + ':' + cm.indexFromPos(cm.getCursor('head'));
}

function nameCharacter(c) {
    return /[\p{L}\p{N}_$]/u.test(c);
}

function extendSelection() {
    if (selectionKey() !== elogExtendedSelection) { elogSelectionHistory = []; elogExtendedSelection = null; }
    var start = cm.indexFromPos(cm.getCursor('from'));
    var end = cm.indexFromPos(cm.getCursor('to'));
    var text = cm.getValue();
    var best = [0, text.length];
    for (var i = 0; i < elogRanges.length; i++) {
        var range = elogRanges[i];
        if (range[0] <= start && range[1] >= end && range[1] > range[0]
            && (range[0] < start || range[1] > end)
            && range[1] - range[0] < best[1] - best[0]) best = range;
    }
    var lineNumber = cm.getCursor('from').line;
    var lineStart = cm.indexFromPos({ line: lineNumber, ch: 0 });
    var lineEnd = lineStart + cm.getLine(lineNumber).length;
    if (lineStart <= start && lineEnd >= end && (lineStart < start || lineEnd > end)
        && lineEnd - lineStart < best[1] - best[0]) best = [lineStart, lineEnd];
    if (start === end) {
        var left = start;
        var right = end;
        while (left > 0 && nameCharacter(text.charAt(left - 1))) left--;
        while (right < text.length && nameCharacter(text.charAt(right))) right++;
        if (right > left) best = [left, right];
    }
    if (best[0] === start && best[1] === end) return;
    elogSelectionHistory.push({ anchor: cm.getCursor('anchor'), head: cm.getCursor('head') });
    cm.setSelection(cm.posFromIndex(best[0]), cm.posFromIndex(best[1]));
    elogExtendedSelection = selectionKey();
}

function shrinkSelection() {
    if (selectionKey() !== elogExtendedSelection) { elogSelectionHistory = []; elogExtendedSelection = null; }
    if (elogSelectionHistory.length === 0) return;
    var previous = elogSelectionHistory.pop();
    cm.setSelection(previous.anchor, previous.head);
    elogExtendedSelection = selectionKey();
}

function matchingBracket() {
    var caret = cm.indexFromPos(cm.getCursor());
    var target = elogPairs[caret];
    if (target === undefined && caret > 0) target = elogPairs[caret - 1];
    if (target !== undefined) cm.setCursor(cm.posFromIndex(target));
}
