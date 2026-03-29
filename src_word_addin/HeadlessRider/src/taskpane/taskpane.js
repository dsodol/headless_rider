/* global Office, Word */

var HR_BASE = window.location.origin;

Office.onReady(function (info) {
    if (info.host === Office.HostType.Word) {
        document.getElementById("new-from-selection-btn").onclick = newFromSelection;
        document.getElementById("translate-selection-btn").onclick = translateSelection;
        document.getElementById("send-selection-btn").onclick = sendSelection;
        document.getElementById("send-doc-btn").onclick = sendDocument;
        document.getElementById("refresh-btn").onclick = refreshSessions;
        refreshSessions();
        setStatus("Ready");
    }
});

function setStatus(text) {
    document.getElementById("status-bar").textContent = text;
}

function setResult(text, isError) {
    var el = document.getElementById("result");
    el.textContent = text;
    el.className = isError ? "result error" : "result success";
}

function refreshSessions() {
    fetch(HR_BASE + "/api/sessions")
        .then(function (r) { return r.json(); })
        .then(function (sessions) {
            var select = document.getElementById("session-select");
            var current = select.value;
            select.innerHTML = '<option value="">-- New Session --</option>';
            sessions.forEach(function (s) {
                var opt = document.createElement("option");
                opt.value = s.sessionId;
                opt.textContent = s.name || s.sessionId;
                select.appendChild(opt);
            });
            // Restore selection if still valid
            if (current) {
                select.value = current;
            }
            setStatus("Ready (" + sessions.length + " sessions)");
        })
        .catch(function (err) {
            setStatus("Cannot reach HR: " + err.message);
        });
}

function getSelectedSessionId() {
    var val = document.getElementById("session-select").value;
    return val || null;
}

function newFromSelection() {
    setStatus("Reading selection...");
    Word.run(function (context) {
        var selection = context.document.getSelection();
        selection.load("text");
        return context.sync().then(function () {
            var text = selection.text;
            if (!text || !text.trim()) {
                setResult("No text selected", true);
                setStatus("Ready");
                return;
            }
            setStatus("Creating session...");
            fetch(HR_BASE + "/api/new-from-selection", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ selection: text })
            })
            .then(function (r) { return r.json(); })
            .then(function (data) {
                if (data.ok) {
                    setResult("Session created", false);
                    refreshSessions();
                } else {
                    setResult("Error: " + (data.error || "unknown"), true);
                }
                setStatus("Ready");
            })
            .catch(function (err) {
                setResult("Failed: " + err.message, true);
                setStatus("Ready");
            });
        });
    }).catch(function (err) {
        setResult("Error: " + err.message, true);
        setStatus("Ready");
    });
}

function translateSelection() {
    setStatus("Reading selection...");
    Word.run(function (context) {
        var selection = context.document.getSelection();
        selection.load("text");
        return context.sync().then(function () {
            var text = selection.text;
            if (!text || !text.trim()) {
                setResult("No text selected", true);
                setStatus("Ready");
                return;
            }
            setStatus("Creating session...");
            fetch(HR_BASE + "/api/new-from-selection", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    selection: text,
                    instruction: "Translate to English and Russian. Discuss nuances.",
                    send: true
                })
            })
            .then(function (r) { return r.json(); })
            .then(function (data) {
                if (data.ok) {
                    setResult("Translation session created", false);
                    refreshSessions();
                } else {
                    setResult("Error: " + (data.error || "unknown"), true);
                }
                setStatus("Ready");
            })
            .catch(function (err) {
                setResult("Failed: " + err.message, true);
                setStatus("Ready");
            });
        });
    }).catch(function (err) {
        setResult("Error: " + err.message, true);
        setStatus("Ready");
    });
}

function sendSelection() {
    setStatus("Reading selection...");
    Word.run(function (context) {
        var selection = context.document.getSelection();
        var ooxmlResult = selection.getOoxml();
        return context.sync().then(function () {
            var ooxml = ooxmlResult.value;
            if (!ooxml || !ooxml.trim()) {
                setResult("No text selected", true);
                setStatus("Ready");
                return;
            }
            sendToHR(null, ooxml);
        });
    }).catch(function (err) {
        setResult("Error: " + err.message, true);
        setStatus("Ready");
    });
}

function sendDocument() {
    setStatus("Reading document...");
    Word.run(function (context) {
        var body = context.document.body;
        var ooxmlResult = body.getOoxml();
        return context.sync().then(function () {
            var ooxml = ooxmlResult.value;
            if (!ooxml || !ooxml.trim()) {
                setResult("Document is empty", true);
                setStatus("Ready");
                return;
            }
            sendToHR(ooxml, null);
        });
    }).catch(function (err) {
        setResult("Error: " + err.message, true);
        setStatus("Ready");
    });
}

function sendToHR(documentText, selection) {
    setStatus("Sending...");

    var payload = {
        sessionId: getSelectedSessionId(),
        documentText: documentText,
        selection: selection,
        fileName: Office.context.document.url || "Word Document"
    };

    fetch(HR_BASE + "/api/send", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload)
    })
    .then(function (r) { return r.json(); })
    .then(function (data) {
        if (data.ok) {
            setResult("Sent successfully", false);
            refreshSessions();
        } else {
            setResult("Error: " + (data.error || "unknown"), true);
        }
        setStatus("Ready");
    })
    .catch(function (err) {
        setResult("Failed to send: " + err.message, true);
        setStatus("Ready");
    });
}
