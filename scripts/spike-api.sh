#!/bin/sh
# Spike 2 (risks 2 and 7): replay the Synology Photos calls with curl, on the NAS over SSH.
#
#   sh spike-api.sh <account>            prompts for the password
#   OTP=123456 sh spike-api.sh <account> for an account with 2FA
#
# Prints the login result, the first page of favourites from Personal and Shared Space, and saves
# the XL thumbnail of the first favourite to ./spike-thumb-<space>.jpg. Run it once per family account
# after each person has hearted one photo, and compare the item IDs (risk 7).
#
# If the favourites calls fail, capture the real call in Chrome DevTools (Synology Photos → Favourites,
# Network tab, filter "entry.cgi") and set FAV_PERSONAL / FAV_SHARED below to its api/method/version
# and extra parameters. Whatever works goes into conf/frame.conf as favourites.personal / favourites.shared.
set -eu

ACCOUNT=${1:?usage: spike-api.sh <account>}
API=${API:-http://127.0.0.1:5000/webapi/entry.cgi}
FAV_PERSONAL=${FAV_PERSONAL:-api=SYNO.Foto.Browse.Item&method=list_with_filter&version=7&favorite=%5Btrue%5D}
FAV_SHARED=${FAV_SHARED:-api=SYNO.FotoTeam.Browse.Item&method=list_with_filter&version=7&favorite=%5Btrue%5D}   # captured in DevTools
SESSION=${SESSION-}   # empty = no session parameter (spike 2: session=SynologyPhotos gave 402 for non-admins)
SESSION_ARG=""; [ -n "$SESSION" ] && SESSION_ARG="--data-urlencode session=$SESSION"
ADDITIONAL='additional=%5B%22thumbnail%22%2C%22resolution%22%2C%22orientation%22%5D'

printf 'password for %s: ' "$ACCOUNT"; stty -echo; read -r PASS; stty echo; echo

echo "== does port 5000 redirect to HTTPS?"
curl -s -o /dev/null -w '%{http_code} %{redirect_url}\n' "$API?api=SYNO.API.Info&version=1&method=query&query=SYNO.API.Auth"

OTP_ARGS=""
[ -n "${OTP:-}" ] && OTP_ARGS="--data-urlencode otp_code=$OTP --data-urlencode enable_device_token=yes --data-urlencode device_name=frame-indexer"

echo "== login (session=${SESSION:-<none>})"
LOGIN=$(curl -s "$API" --data-urlencode api=SYNO.API.Auth --data-urlencode version=6 --data-urlencode method=login \
  --data-urlencode "account=$ACCOUNT" --data-urlencode "passwd=$PASS" $SESSION_ARG \
  --data-urlencode format=sid $OTP_ARGS)
echo "$LOGIN" | sed -e 's/"sid":"[^"]*"/"sid":"<hidden>"/' -e 's/"did":"[^"]*"/"did":"<hidden>"/' -e 's/"device_id":"[^"]*"/"device_id":"<hidden>"/'
SID=$(echo "$LOGIN" | sed -n 's/.*"sid":"\([^"]*\)".*/\1/p')
[ -n "$SID" ] || { echo "login failed"; exit 1; }

for SPACE in ${SPACES:-shared}; do   # SPACES="personal shared" to try both
  if [ "$SPACE" = personal ]; then BASE=$FAV_PERSONAL; THUMB=SYNO.Foto.Thumbnail; else BASE=$FAV_SHARED; THUMB=SYNO.FotoTeam.Thumbnail; fi
  echo "== favourites, $SPACE space ($BASE)"
  LIST=$(curl -s "$API" -d "$BASE&offset=0&limit=5&$ADDITIONAL&_sid=$SID")
  echo "$LIST"
  ID=$(echo "$LIST" | sed -n 's/.*"id":\([0-9]*\).*/\1/p' | head -1)
  KEY=$(echo "$LIST" | sed -n 's/.*"cache_key":"\([^"]*\)".*/\1/p' | head -1)
  if [ -n "$ID" ] && [ -n "$KEY" ]; then
    echo "== XL thumbnail of item $ID"
    curl -s -o "spike-thumb-$SPACE.jpg" -w '%{http_code} %{content_type} %{size_download} bytes\n' "$API" \
      -d "api=$THUMB&method=get&version=1&id=$ID&cache_key=$KEY&type=unit&size=xl&_sid=$SID"
  fi
done

echo "== logout"
curl -s "$API" -d "api=SYNO.API.Auth&version=6&method=logout${SESSION:+&session=$SESSION}&_sid=$SID"; echo
