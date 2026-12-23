#!/usr/bin/env bash
# scripts/deploy.sh with the NAS admin login from 1Password: no typing, no password in a file.
#
#   scripts/deploy-op.sh [--run <run-id> | --rollback]
#
# Settings come from the environment or from .deploy.env in the repo root (gitignored: the repo is
# public, so the item and address stay out of it):
#
#   FRAME_OP_ITEM="op://<vault>/<item>"   # the 1Password item with fields "username" and "password"
#   FRAME_NAS_HOST=<nas-ip>               # or a Host alias from ~/.ssh/config
#
# Needs the 1Password CLI (op) with the desktop app integration or `op signin`. 1Password may ask
# for Touch ID once. SSH still has to be turned on in DSM by hand.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
env_file="$here/../.deploy.env"
# Values already in the environment win over the file.
op_item="${FRAME_OP_ITEM:-}"; nas_host="${FRAME_NAS_HOST:-}"
# shellcheck source=/dev/null
if [ -f "$env_file" ]; then . "$env_file"; fi
FRAME_OP_ITEM="${op_item:-${FRAME_OP_ITEM:-}}"; FRAME_NAS_HOST="${nas_host:-${FRAME_NAS_HOST:-}}"

: "${FRAME_OP_ITEM:?set FRAME_OP_ITEM (e.g. in .deploy.env) to op://<vault>/<item>}"
: "${FRAME_NAS_HOST:?set FRAME_NAS_HOST (e.g. in .deploy.env) to the NAS address}"
case "$FRAME_NAS_HOST" in *"<"*) echo "FRAME_NAS_HOST is still a placeholder: $FRAME_NAS_HOST"; exit 2 ;; esac
command -v op >/dev/null || { echo "the 1Password CLI (op) is not installed"; exit 2; }

user="$(op read --no-newline "$FRAME_OP_ITEM/username")"
[ -n "$user" ] || { echo "no username in $FRAME_OP_ITEM"; exit 1; }

export FRAME_OP_ITEM
export FRAME_NAS="$user@$FRAME_NAS_HOST"
export FRAME_ASKPASS="$here/op-askpass.sh"
exec "$here/deploy.sh" "$@"
