#!/usr/bin/env bash
# Vendors the selected native API v2 contract fixtures from a silo-server
# checkout into shared/src/commonTest/resources/api/v2/fixtures.
#
# Usage: scripts/sync-apiv2-fixtures.sh /path/to/silo-server
#
# Only the fixtures the Android client consumes are copied (the four pilot
# operations, the probe's system-info body, the device sign-in and server
# identity bodies, the external sign-in bodies, the image capability body, the
# item detail, theme music and seek-preview bodies, the search capabilities and
# title collections bodies, the person missing-titles bodies, and the generic problem bodies) plus fixtures.schema.json and an index.json
# filtered to the vendored entries. The full OpenAPI document is never
# vendored. SOURCE records the exact server commit in the repository's
# key=value convention.
set -euo pipefail

SERVER_DIR="${1:?usage: $0 /path/to/silo-server}"
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$REPO_ROOT/shared/src/commonTest/resources/api/v2/fixtures"
SRC="$SERVER_DIR/contracts/api/v2/fixtures"
SCHEMA="$SERVER_DIR/contracts/api/v2/fixtures.schema.json"

SELECTED=(
  get_system_info_ok
  get_setup_status_ok
  get_current_user_ok
  list_progress_ok
  list_progress_profile_header_required
  list_progress_offset_rejected
  update_profile_ok
  update_profile_null_not_clearable
  authentication_required
  validation_failed_body
  not_found
  rate_limited
  profile_verification_required
  not_acceptable
  start_device_login_ok
  poll_device_login_ok
  poll_device_login_opened
  cancel_device_login_ok
  get_device_login_ok
  get_device_login_capability_ok
  server_identity_ok
  server_connections_ok
  list_auth_providers_ok
  get_oauth_handshake_capabilities_ok
  get_external_sign_in_capabilities_ok
  complete_oauth_login_native_ok
  complete_oauth_login_invalid_grant
  list_account_identities_ok
  create_account_identity_link_ticket_ok
  create_account_identity_link_ticket_wrong_password
  complete_account_identity_link_invalid_grant
  delete_account_identity_last_sign_in_method
  refresh_session_provider_unavailable
  sign_in_with_network_identity_ok
  sign_in_with_network_identity_off_overlay
  link_account_identity_with_network_ok
  get_image_capabilities_ok
  get_catalog_item_ok
  theme_songs_capability
  theme_songs_playback
  theme_songs_playback_converted
  theme_songs_playback_not_acceptable
  get_watch_trickplay_ok
  get_watch_trickplay_not_found
  get_catalog_search_capabilities_ok
  list_catalog_item_collections_ok
  list_catalog_item_collections_single_preview
  get_person_missing_titles_capability_ok
  list_person_missing_titles_ok
  list_person_missing_titles_not_found
)

[ -d "$SRC" ] || { echo "no fixtures at $SRC" >&2; exit 1; }
[ -f "$SCHEMA" ] || { echo "no schema at $SCHEMA" >&2; exit 1; }

mkdir -p "$DEST"
find "$DEST" -maxdepth 1 -name '*.json' -delete
for name in "${SELECTED[@]}"; do
  cp "$SRC/$name.json" "$DEST/$name.json"
done
cp "$SCHEMA" "$DEST/fixtures.schema.json"

# index.json keeps the server's entry objects byte-for-byte but only for the
# vendored bodies, so a test can iterate it and expect every body_file to exist.
SELECTED_CSV="$(IFS=,; echo "${SELECTED[*]}")" python3 - "$SRC/index.json" "$DEST/index.json" <<'PY'
import json, os, sys
selected = set(os.environ["SELECTED_CSV"].split(","))
with open(sys.argv[1]) as f:
    index = json.load(f)
index["fixtures"] = [e for e in index["fixtures"] if e["name"] in selected]
missing = selected - {e["name"] for e in index["fixtures"]}
if missing:
    sys.exit("fixtures missing from server index: %s" % ", ".join(sorted(missing)))
with open(sys.argv[2], "w") as f:
    json.dump(index, f, indent=2)
    f.write("\n")
PY

COMMIT="$(git -C "$SERVER_DIR" rev-parse HEAD)"
REF="$(git -C "$SERVER_DIR" rev-parse --abbrev-ref HEAD)"
# A checkout whose fixtures differ from its HEAD is a local snapshot: the
# commit named below does not contain these bodies, so SOURCE says so.
SNAPSHOT=committed
if [ -n "$(git -C "$SERVER_DIR" status --porcelain -- contracts/api/v2/fixtures contracts/api/v2/fixtures.schema.json)" ]; then
  SNAPSHOT=uncommitted
  echo "warning: $SRC has uncommitted changes; SOURCE records a local snapshot" >&2
fi
cat > "$DEST/SOURCE" <<EOS
repository=https://github.com/Silo-Server/silo-server
path=contracts/api/v2/fixtures
commit=$COMMIT
ref=$REF
snapshot=$SNAPSHOT
api_major=2

snapshot=uncommitted means the bodies were copied from a server checkout with
uncommitted fixture changes on top of that commit, so the commit alone does
not reproduce them. Re-vendor from a server commit that contains them before
relying on this record.

Byte-identical copies of a subset of the server's native API v2 contract
fixtures; do not hand-edit any of them. The server generates them through its
real v2 router (make apiv2-fixtures) and validates the bodies against the
committed OpenAPI artifact. Only the fixtures the Android pilot consumes are
vendored here, and index.json is filtered to those entries; the OpenAPI
document itself is never vendored. Re-vendor with
scripts/sync-apiv2-fixtures.sh <server checkout> and run :shared:testDebugUnitTest.

ApiV2ContractTest decodes every body here with the production SiloJson.
EOS
echo "wrote ${#SELECTED[@]} fixtures to $DEST (server commit $COMMIT)"
