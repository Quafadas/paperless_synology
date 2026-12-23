#!/bin/sh
# SSH_ASKPASS helper for scripts/deploy.sh: answers password prompts from 1Password.
# FRAME_OP_ITEM is the item's secret reference without the field, e.g. "op://<vault>/<item>".
# Any other prompt (a new host key, a verification code) is asked on the terminal.
case "$1" in
  *assword*) exec op read --no-newline "${FRAME_OP_ITEM:?FRAME_OP_ITEM not set}/password" ;;
  *)
    printf '%s' "$1" > /dev/tty
    IFS= read -r answer < /dev/tty
    printf '%s\n' "$answer"
    ;;
esac
