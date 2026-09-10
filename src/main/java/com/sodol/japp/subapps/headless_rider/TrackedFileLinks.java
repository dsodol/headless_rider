package com.sodol.japp.subapps.headless_rider;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Local names for the files in a chat's selected shared sets. Ambiguous suffixes map to null. */
public class TrackedFileLinks {
    private final Map<String, String> aliases = new LinkedHashMap<>();

    public TrackedFileLinks(Path workingDirectory, List<Path> files) {
        for (Path file : files) {
            Path path = workingDirectory.resolve(file).toAbsolutePath().normalize();
            add(path.toString(), path.toString());
            for (int i = 0; i < path.getNameCount(); i++) {
                add(path.subpath(i, path.getNameCount()).toString(), path.toString());
            }
        }
    }

    private void add(String name, String path) {
        String key = key(name);
        if (!aliases.containsKey(key)) aliases.put(key, path);
        else if (aliases.get(key) == null || !Path.of(aliases.get(key)).equals(Path.of(path))) aliases.put(key, null);
    }

    private static String key(String name) {
        return name.replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    public Map<String, String> aliases() { return aliases; }

    public Path resolve(String name) {
        String path = aliases.get(key(name));
        return path == null ? null : Path.of(path);
    }

    // Text-node processing preserves Markdown structure, code formatting and existing anchors.
    public static final String SCRIPT = """
            function createTrackedFileMatcher(aliases) {
                const names = Object.keys(aliases).sort((a, b) => b.length - a.length);
                const escape = s => s.replace(/[.*+?^$()|[\\]{}\\\\]/g, '\\\\$&');
                const alternatives = names.map(s => s.split('/').map(escape).join('[/\\\\\\\\]'));
                const pattern = alternatives.length ? new RegExp('(?:' + alternatives.join('|') + '):([0-9]+)', 'gi') : null;
                const pathCharacter = /[\\p{L}\\p{N}_$./\\\\:~@+-]/u;
                return function(text) {
                    const matches = [];
                    if (!pattern) return matches;
                    pattern.lastIndex = 0;
                    for (let m; (m = pattern.exec(text)); ) {
                        const start = m.index, end = pattern.lastIndex;
                        if (start > 0 && pathCharacter.test(text[start - 1])) continue;
                        if (end < text.length && /[\\p{L}\\p{N}_]/u.test(text[end])) continue;
                        if (text[end] === '.' && /[0-9]/.test(text[end + 1] || '')) continue;
                        const name = m[0].slice(0, m[0].lastIndexOf(':')).replace(/\\\\/g, '/').toLowerCase();
                        const path = aliases[name], line = Number(m[1]);
                        if (!path || !Number.isInteger(line) || line < 1 || line > 2147483647) continue;
                        matches.push({ start, end, name, path, line, text: m[0] });
                    }
                    return matches;
                };
            }
            
            function installTrackedFileLinks() {
                const chat = document.getElementById('chat');
                let matchFiles = createTrackedFileMatcher({});
                const style = document.createElement('style');
                style.textContent = 'a.tracked-file-link { color: #1a73e8; text-decoration: underline; cursor: pointer; font: inherit; }';
                document.head.appendChild(style);
            
                function linkText(root) {
                    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
                    const nodes = [];
                    for (let node; (node = walker.nextNode()); ) {
                        const parent = node.parentElement;
                        if (parent && parent.closest('.content, .tool-body') &&
                                !parent.closest('a, script, style, textarea, button')) nodes.push(node);
                    }
                    for (const node of nodes) {
                        const text = node.nodeValue, matches = matchFiles(text);
                        if (!matches.length) continue;
                        const fragment = document.createDocumentFragment();
                        let end = 0;
                        for (const m of matches) {
                            fragment.appendChild(document.createTextNode(text.slice(end, m.start)));
                            const link = document.createElement('a');
                            link.className = 'tracked-file-link';
                            link.href = '#';
                            link.dataset.trackedFile = m.name;
                            link.dataset.line = String(m.line);
                            link.title = m.path + ':' + m.line;
                            link.textContent = m.text;
                            fragment.appendChild(link);
                            end = m.end;
                        }
                        fragment.appendChild(document.createTextNode(text.slice(end)));
                        node.replaceWith(fragment);
                    }
                }
                const options = { childList: true, characterData: true, subtree: true };
                const observer = new MutationObserver(records => {
                    observer.disconnect();
                    const roots = new Set();
                    for (const record of records) {
                        if (record.type === 'characterData') {
                            if (record.target.parentElement) roots.add(record.target.parentElement);
                        } else {
                            for (const node of record.addedNodes) {
                                const root = node.nodeType === 3 ? node.parentElement : node;
                                if (root && chat.contains(root)) roots.add(root);
                            }
                        }
                    }
                    roots.forEach(linkText);
                    observer.observe(chat, options);
                });
                window.setTrackedFiles = function(aliases) {
                    observer.disconnect();
                    for (const link of chat.querySelectorAll('a.tracked-file-link')) {
                        const parent = link.parentNode;
                        link.replaceWith(document.createTextNode(link.textContent));
                        parent.normalize();
                    }
                    matchFiles = createTrackedFileMatcher(aliases);
                    linkText(chat);
                    observer.observe(chat, options);
                };
                chat.addEventListener('click', event => {
                    const link = event.target.closest('a');
                    if (!link || !chat.contains(link)) return;
                    // Markdown may already have made a file reference into an anchor. Use the same local route.
                    const label = link.textContent.trim(), matches = matchFiles(label);
                    const match = matches.length === 1 && matches[0].start === 0 && matches[0].end === label.length
                            ? matches[0] : null;
                    if (!match) return;
                    event.preventDefault();
                    event.stopPropagation();
                    window.chrome.webview.postMessage(JSON.stringify({
                        type: 'tracked-file', name: match.name, line: match.line
                    }));
                });
                observer.observe(chat, options);
            }
            
            """;
}
