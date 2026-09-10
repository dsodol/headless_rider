// Run runTrackedFileLinkChecks(createTrackedFileMatcher) with TrackedFileLinks.SCRIPT loaded.
function runTrackedFileLinkChecks(createTrackedFileMatcher) {
    const aliases = {
    "file.java": "C:/repo/file.java",
    "src/file.java": "C:/repo/file.java",
    "c:/repo/src/file.java": "C:/repo/file.java",
    "duplicate.elog": null,
    "a/duplicate.elog": "C:/a/duplicate.elog",
    "b/duplicate.elog": "C:/b/duplicate.elog",
    "my file [2].md": "C:/my file [2].md",
    ".env": "C:/.env",
    "résumé.elog": "C:/résumé.elog",
    "operator+.elog": "C:/operator+.elog"
};
    const cases = [
    [
        "file.java:58",
        [
            "file.java:58"
        ]
    ],
    [
        "`file.java:58` and file.java:59.",
        [
            "file.java:58",
            "file.java:59"
        ]
    ],
    [
        "(FILE.JAVA:58),",
        [
            "FILE.JAVA:58"
        ]
    ],
    [
        "src/file.java:58",
        [
            "src/file.java:58"
        ]
    ],
    [
        "src\\file.java:58",
        [
            "src\\file.java:58"
        ]
    ],
    [
        "C:\\repo\\src\\file.java:58",
        [
            "C:\\repo\\src\\file.java:58"
        ]
    ],
    [
        "other/file.java:58",
        []
    ],
    [
        "myfile.java:58",
        []
    ],
    [
        "file.java:0",
        []
    ],
    [
        "file.java:-1",
        []
    ],
    [
        "file.java:58abc",
        []
    ],
    [
        "file.java:58.5",
        []
    ],
    [
        "file.java:9999999999999",
        []
    ],
    [
        "https://host/file.java:58",
        []
    ],
    [
        "duplicate.elog:58",
        []
    ],
    [
        "a/duplicate.elog:58",
        [
            "a/duplicate.elog:58"
        ]
    ],
    [
        "b\\duplicate.elog:59",
        [
            "b\\duplicate.elog:59"
        ]
    ],
    [
        "my file [2].md:58",
        [
            "my file [2].md:58"
        ]
    ],
    [
        ".env:1",
        [
            ".env:1"
        ]
    ],
    [
        "résumé.elog:58",
        [
            "résumé.elog:58"
        ]
    ],
    [
        "operator+.elog:58",
        [
            "operator+.elog:58"
        ]
    ],
    [
        "file.java:58:9",
        [
            "file.java:58"
        ]
    ],
    [
        "file.java:58-60",
        [
            "file.java:58"
        ]
    ],
    [
        "prefix-file.java:58",
        []
    ],
    [
        "éfile.java:58",
        []
    ],
    [
        "file.java:2147483647",
        [
            "file.java:2147483647"
        ]
    ],
    [
        "file.java:2147483648",
        []
    ],
    [
        "file.java:00058",
        [
            "file.java:00058"
        ]
    ],
    [
        "",
        []
    ],
    [
        "untracked.elog:58",
        []
    ]
];
    const matcher = createTrackedFileMatcher(aliases);
    for (const [input, expected] of cases) {
        const actual = matcher(input).map(match => match.text);
        if (JSON.stringify(actual) !== JSON.stringify(expected)) {
            throw new Error(JSON.stringify({ input, expected, actual }));
        }
    }
    if (matcher('file.java:58')[0].line !== 58) throw new Error('Line must be numeric and 1-based');
    if (matcher('file.java:58')[0].path !== 'C:/repo/file.java') throw new Error('Use the original local path');
    if (createTrackedFileMatcher({})('file.java:58').length) throw new Error('Empty sets must remove links');
    return cases.length + 3;
}
