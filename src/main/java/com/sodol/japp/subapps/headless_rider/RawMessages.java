package com.sodol.japp.subapps.headless_rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sodol.japp.core.App;
import com.sodol.japp.core.FontDataCfg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.lang.invoke.MethodHandles;

/** HR's raw message surface, also used by UCAI's saved/live session diagnostics. */
public final class RawMessages {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
    private static final ObjectMapper rawMapper = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final String RAW_FONT_PLACEHOLDER = "/*RAW_FONT*/";
    private static final String RAW_HTML_TEMPLATE = """
            <!DOCTYPE html>
            <html>
            <head><style>
                body { background: white; color: #333; margin: 0; padding: 16px; /*RAW_FONT*/ }
                .line { margin-bottom: 8px; padding: 6px 8px; border-left: 3px solid #aaa; }
                .line-input { border-left-color: #4a90d9; background: #f0f6ff; }
                .line-stderr { border-left-color: #c87820; background: #fff7ed; }
                summary { cursor: pointer; white-space: pre-wrap; overflow-wrap: anywhere; }
                .preview { color: #777; }
                pre { margin: 6px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; font: inherit; }
                button { margin: 4px 8px 0 0; }
            </style></head>
            <body><div id="raw"><div id="chat"></div></div>
            <script>
            var _stickyThreshold = 24;
            var _rawBatch = null;
            var _transcriptItems = Object.create(null);
            function _atBottom() {
                if (_rawBatch) return _rawBatch.stick;
                return (window.innerHeight + window.scrollY) >= (document.body.scrollHeight - _stickyThreshold);
            }
            function _maybeScroll(stick) {
                if (!_rawBatch && stick) window.scrollTo(0, document.body.scrollHeight);
            }
            function beginRawBatch() {
                _rawBatch = {stick: _atBottom()};
            }
            function endRawBatch() {
                var batch = _rawBatch;
                _rawBatch = null;
                if (batch) _maybeScroll(batch.stick);
            }
            var _rawExpansion = 0;
            function addRaw(json, isInput, label, meta, pretty, formatted) {
                var stick = _atBottom();
                var d = document.createElement('details');
                d.className = 'line ' + (isInput ? 'line-input' : 'line-output');
                if (label === 'stderr') d.classList.add('line-stderr');
                var heading = (meta ? meta + ' · ' : '') + (label || (isInput ? 'stdin' : 'stdout'));
                var summary = document.createElement('summary');
                summary.textContent = heading.length > 240 ? heading.slice(0, 240) + '…' : heading;
                var preview = document.createElement('span');
                preview.className = 'preview';
                preview.textContent = ' · ' + json.slice(0, 160).replace(/\\s+/g, ' ') + (json.length > 160 ? '…' : '');
                summary.appendChild(preview);
                d.appendChild(summary);
                var body = null;
                d._syncRawBody = function() {
                    if (!d.open) {
                        if (body) body.remove();
                        body = null;
                        return;
                    }
                    if (body) return;
                    body = document.createElement('div');
                    body.className = 'raw-body';
                    if (heading.length > 240) {
                        var metadata = document.createElement('pre');
                        metadata.className = 'raw-metadata';
                        metadata.textContent = heading;
                        body.appendChild(metadata);
                    }
                    var copy = document.createElement('button');
                    copy.textContent = 'Copy raw';
                    copy.onclick = function() {
                        window.chrome.webview.postMessage(JSON.stringify({type:'copy-raw',text:json}));
                    };
                    body.appendChild(copy);
                    var pre = document.createElement('pre');
                    pre.className = 'raw-text';
                    pre.textContent = pretty !== false && typeof formatted === 'string' ? formatted : json;
                    body.appendChild(pre);
                    d.appendChild(body);
                };
                d.addEventListener('toggle', d._syncRawBody);
                document.getElementById('chat').appendChild(d);
                _maybeScroll(stick);
                return d;
            }
            function _setRawOpen(d, open) {
                d.open = open;
                d._syncRawBody();
            }
            function addMsg(label, role, text) {
                var d = addRaw(text, false, label || 'Session', '', false);
                _setRawOpen(d, true);
                return d;
            }
            function collapseAll() {
                ++_rawExpansion;
                document.querySelectorAll('#chat details[open]').forEach(function(d){_setRawOpen(d, false);});
            }
            function expandAll() {
                var generation = ++_rawExpansion;
                var rows = document.querySelectorAll('#chat details');
                var next = 0;
                function expandChunk() {
                    if (generation !== _rawExpansion) return;
                    var end = Math.min(next + 32, rows.length);
                    for (; next < end; next++) {
                        if (rows[next].isConnected) _setRawOpen(rows[next], true);
                    }
                    if (next < rows.length) setTimeout(expandChunk, 0);
                }
                expandChunk();
            }
            function upsertTranscriptItem(id, render) {
                var old = _transcriptItems[id];
                var current = render();
                _transcriptItems[id] = current;
                if (old && old.parentNode) {
                    var open = old.open;
                    _setRawOpen(old, false);
                    old.parentNode.replaceChild(current, old);
                    _setRawOpen(current, open);
                }
            }
            </script>
            </body>
            </html>
            """;

    /** The raw surface is shared with database-backed programmatic session views. */
    static String html(App app) {
        FontDataCfg font = app.getDefaultMonospacedFontDataCfg();
        return RAW_HTML_TEMPLATE.replace(RAW_FONT_PLACEHOLDER, "font-family: '"
                + font.getName() + "', monospace; font-size: " + font.getHeight() + "pt;");
    }

    /** Format without JavaScript number rounding or dropping trailing non-JSON text. */
    public static String format(String text) {
        try {
            JsonNode value = rawMapper.readTree(text);
            return value == null ? text : value.toPrettyString();
        } catch (IOException | RuntimeException error) { return text; }
    }

    static boolean copyMessage(String message) {
        try {
            JsonNode request = rawMapper.readTree(message);
            if (!"copy-raw".equals(request.path("type").asText())) return false;
            org.eclipse.swt.dnd.Clipboard clipboard = new org.eclipse.swt.dnd.Clipboard(
                    org.eclipse.swt.widgets.Display.getCurrent());
            try {
                String text = request.path("text").asText();
                if (!text.isEmpty()) clipboard.setContents(new Object[] { text },
                        new org.eclipse.swt.dnd.Transfer[] { org.eclipse.swt.dnd.TextTransfer.getInstance() });
            } finally { clipboard.dispose(); }
            return true;
        } catch (IOException error) {
            log.warn("Could not read raw copy request", error);
            return false;
        }
    }

}
