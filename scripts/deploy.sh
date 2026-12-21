#!/usr/bin/env bash
# Deploys the CI-built binaries to the NAS and restarts frame-server. Run it on the Mac.
#
#   FRAME_NAS=<admin-account>@<nas-ip> scripts/deploy.sh            # build of the commit on origin/main
#   FRAME_NAS=... scripts/deploy.sh --run <run-id>                  # a particular CI run
#   FRAME_NAS=... scripts/deploy.sh --rollback                      # put the previous binaries back
#
# FRAME_NAS can also be a Host alias from ~/.ssh/config (port, user, key).
# Optional: FRAME_LINK=static (default dynamic), FRAME_ROOT (default /volume1/frame).
#
# Needs: gh (logged in), SSH turned on in DSM (Control Panel → Terminal & SNMP), an admin account.
# You are asked for the SSH login once and for the sudo password once.
#
# On the NAS it checks the files against their SHA-256, runs each new binary once (no arguments: it
# must print its usage, which proves it loads on this NAS's glibc), keeps the old ones as
# bin/<name>.prev, swaps the new ones in with a rename, and restarts frame-server through its Task
# Scheduler task. The indexer is not run; its next scheduled run uses the new binary.
set -euo pipefail

nas="${FRAME_NAS:?set FRAME_NAS to <admin-account>@<nas-ip> or an ssh Host alias}"
link="${FRAME_LINK:-dynamic}"
root="${FRAME_ROOT:-/volume1/frame}"
bins=(frame-server frame-indexer)

run_id=""
mode=deploy
case "${1:-}" in
  "")         ;;
  --run)      run_id="${2:?--run needs a run id}" ;;
  --rollback) mode=rollback ;;
  *)          sed -n '2,8p' "$0"; exit 2 ;;
esac

work="$(mktemp -d)"
ssh_opts=(-o ControlMaster=auto -o "ControlPath=$work/cm-%C" -o ControlPersist=120)
cleanup() {
  ssh "${ssh_opts[@]}" -O exit "$nas" 2>/dev/null || true
  rm -rf "$work"
}
trap cleanup EXIT

# Runs as root on the NAS: $1 = upload dir ("" for rollback), $2 = frame root, $3 = rollback|deploy.
remote_script='
set -eu
dir="$1"; root="$2"; mode="$3"
bin="$root/bin"
cd "$bin"

if [ "$mode" = rollback ]; then
  for b in frame-server frame-indexer; do
    [ -f "$b.prev" ] || { echo "no $b.prev to go back to"; exit 1; }
  done
  for b in frame-server frame-indexer; do
    cp -p "$b.prev" ".$b.new" && mv -f ".$b.new" "$b"
    echo "restored $b from $b.prev"
  done
else
  cd "$dir"
  tar -xf bundle.tar
  sha256sum -c SHA256SUMS
  for b in frame-server frame-indexer; do
    chmod 755 "$b"
    # With no arguments both print their usage and exit 2. Anything else (126, 127, a loader
    # error about GLIBC) means this build cannot run here: stop before touching bin/.
    set +e; out="$(./"$b" 2>&1)"; rc=$?; set -e
    if [ "$rc" -ne 2 ]; then
      echo "$b does not run on this NAS (exit $rc), nothing changed:"; echo "$out"; exit 1
    fi
  done
  for b in frame-server frame-indexer; do
    [ -f "$bin/$b" ] && cp -p "$bin/$b" "$bin/$b.prev"
    cp "$b" "$bin/.$b.new"
    chown frame:users "$bin/.$b.new"
    chmod 755 "$bin/.$b.new"
    mv -f "$bin/.$b.new" "$bin/$b"    # a rename: an indexer that is running keeps its old file
    echo "installed $b ($(wc -c < "$bin/$b") bytes), old one kept as $b.prev"
  done
fi

# Restart frame-server.
if pgrep -x frame-server >/dev/null; then
  pkill -x frame-server
  i=0; while pgrep -x frame-server >/dev/null && [ $i -lt 20 ]; do sleep 0.5; i=$((i+1)); done
fi
# Start it through its Task Scheduler task when that can be found, so DSM shows it as running and
# its command line (log redirect, user frame) stays the one in the task. Otherwise start it directly.
id=""
if command -v synoschedtask >/dev/null 2>&1; then
  id="$(synoschedtask --get 2>/dev/null | awk "
    /ID: *\\[/  { match(\$0, /ID: *\\[[0-9]+\\]/); s = substr(\$0, RSTART, RLENGTH); gsub(/[^0-9]/, \"\", s); last = s }
    /Name: *\\[frame-server\\]/ { print last; exit }")"
fi
if [ -n "$id" ] && synoschedtask --run id="$id" >/dev/null 2>&1; then
  echo "frame-server started by its Task Scheduler task (id $id)"
else
  sudo -u frame sh -c "nohup \"$bin/frame-server\" \"$root\" >> \"$root/logs/server.log\" 2>&1 &"
  echo "frame-server started directly (Task Scheduler task not found); the boot-up task takes over at the next reboot"
fi

port="$(sed -n "s/^[[:space:]]*port[[:space:]]*=[[:space:]]*\\([0-9][0-9]*\\).*/\\1/p" "$root/conf/frame.conf" 2>/dev/null | tail -1)"
port="${port:-8090}"
i=0; code=000
while [ $i -lt 20 ]; do
  code="$(curl -s -o /dev/null -w "%{http_code}" "http://127.0.0.1:$port/admin" || true)"
  [ "$code" = 200 ] && break
  sleep 0.5; i=$((i+1))
done
echo "--- logs/server.log"
tail -n 6 "$root/logs/server.log"
if [ "$code" = 200 ]; then echo "OK: /admin answers on :$port"; else echo "frame-server is not answering on :$port (last status $code)"; exit 1; fi
[ -n "$dir" ] && rm -rf "$dir"
exit 0
'

if [ "$mode" = rollback ]; then
  echo "Rolling back on $nas ..."
  ssh "${ssh_opts[@]}" -t "$nas" "sudo sh -c '$(printf %s "$remote_script" | sed "s/'/'\\\\''/g")' deploy '' '$root' rollback"
  exit $?
fi

# 1. Find the CI run.
if [ -z "$run_id" ]; then
  git fetch -q origin main
  sha="$(git rev-parse origin/main)"
  run_id="$(gh run list --workflow build.yml --commit "$sha" --limit 1 --json databaseId --jq '.[0].databaseId // empty')"
  [ -n "$run_id" ] || { echo "no CI run for origin/main ($sha) yet"; exit 1; }
  echo "CI run $run_id for origin/main ${sha:0:7}: $(git log -1 --format=%s "$sha")"
fi
status="$(gh run view "$run_id" --json status,conclusion --jq '.status + " " + .conclusion')"
if [ "${status%% *}" != completed ]; then
  echo "run $run_id is still going; waiting for it ..."
  gh run watch "$run_id" --exit-status >/dev/null || { echo "run $run_id failed"; exit 1; }
elif [ "$status" != "completed success" ]; then
  echo "run $run_id: $status, not deploying"; exit 1
fi

# 2. Download and bundle.
gh run download "$run_id" -n "frame-aarch64-$link" -D "$work/bin"
for b in "${bins[@]}"; do [ -s "$work/bin/$b" ] || { echo "artifact has no $b"; exit 1; }; done
(cd "$work/bin" && shasum -a 256 "${bins[@]}" > SHA256SUMS && tar -cf "$work/bundle.tar" "${bins[@]}" SHA256SUMS)

# 3. Upload over the SSH connection (no SCP/SFTP needed), then install as root.
echo "Uploading to $nas ..."
dir="$(ssh "${ssh_opts[@]}" "$nas" 'd=$(mktemp -d) && cat > "$d/bundle.tar" && echo "$d"' < "$work/bundle.tar")"
ssh "${ssh_opts[@]}" -t "$nas" "sudo sh -c '$(printf %s "$remote_script" | sed "s/'/'\\\\''/g")' deploy '$dir' '$root' deploy"
echo "Done. Turn SSH off again in DSM if you only turned it on for this."
