#!/usr/bin/env bash
# kcp-memory PostToolUse hook
# Wired into ~/.claude/settings.json: PostToolUse → hook.sh
# Fire-and-forget: never blocks Claude Code.
# Passes tool event to kcp-memory daemon on port 7735 if running.

DAEMON_URL="http://localhost:7735"
HOOK_URL="${DAEMON_URL}/scan"

# Only act on Bash tool calls (where interesting work happens)
# For now: trigger a lightweight async scan signal
# Future (v0.2): stream tool events directly to daemon

# Check if daemon is running (fail silently if not)
if curl -sf --max-time 0.5 "${DAEMON_URL}/health" >/dev/null 2>&1; then
    # Fire-and-forget: POST to /scan, don't wait for response
    # The daemon's local listener expects its token (~/.kcp/daemon-token, owner-only).
    # /health above needs none. Without a token file (an older daemon) send no header.
    AUTH=()
    TOKEN_FILE="${HOME}/.kcp/daemon-token"
    if [ -r "${TOKEN_FILE}" ]; then
        TOKEN="$(tr -d '[:space:]' < "${TOKEN_FILE}")"
        [ -n "${TOKEN}" ] && AUTH=(-H "Authorization: Bearer ${TOKEN}")
    fi
    curl -sf --max-time 1 -X POST "${HOOK_URL}" \
         -H "Content-Type: application/json" \
         "${AUTH[@]}" \
         -d '{}' >/dev/null 2>&1 &
fi
