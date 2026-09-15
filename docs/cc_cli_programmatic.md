For the shared Java programmatic client, current features and lifecycle rules, see [CLAUDE_CODE_CLIENT.md](CLAUDE_CODE_CLIENT.md).

One-shot CLI examples:

claude --print  --output-format stream-json  --verbose  --system-prompt="this session is not about software project. It is a chat." --strict-mcp-config --tools="" --mcp-config="docs/mcp_config.json" "list dir"


claude --print  --output-format stream-json  --verbose  --system-prompt="this session is not about software project. It is a chat." --strict-mcp-config --tools="" --mcp-config="{}" "list dir"


