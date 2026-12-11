#!/system/bin/sh
set -eu
umask 077
ROOT=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
export MODDIR=$ROOT MODPATH=$ROOT BINDIR=$ROOT/bin
BASE=/data/adb/efi-manager
PERSIST=/mnt/vendor/persist
DEST=$PERSIST/efisp
CONFIG=$DEST/settings.fat
MNT=$BASE/config
BY=/dev/block/by-name
LOCK=$BASE/operation.lock
WORK=
die() { printf '%s\n' "$*" >&2; exit 1; }
hash_file() { sha256sum "$1" | awk '{print $1}'; }
slot() { case "$(getprop ro.boot.slot_suffix)" in _a) echo _a ;; _b) echo _b ;; *) die 'Cannot determine current slot' ;; esac; }
platform_check() {
  actual=$(getprop ro.soc.model | tr '[:lower:]' '[:upper:]')
  actual=${actual%%-*}
  [ -n "$actual" ] || actual=$(getprop ro.board.platform | tr '[:lower:]' '[:upper:]')
  case "$actual" in SM8845 | SM8850 | CANOE) detected=canoe ;; SM8950 | SM8975 | HAWI) detected=hawi ;; *) die 'Unsupported chip platform' ;; esac
  [ "$(cat "$ROOT/PLATFORM")" = "$detected" ] || die 'Component platform mismatch'
  PLATFORM=$detected
}
persist_check() {
  awk -v point="$PERSIST" '$2 == point && $3 == "ext4" { found=1 } END { exit !found }' /proc/mounts || die 'persist is not mounted as ext4'
  [ ! -L "$DEST" ] || die 'Linked boot directory is unsupported'
  mkdir -p "$DEST"
  [ -z "$(find "$DEST" -type l -print)" ] || die 'Linked boot files are unsupported'
}
rollback() {
  [ -f "$BACKUP/journal" ] || return 0
  failed=0
  awk '{ row[NR]=$0 } END { for (i=NR;i>0;i--) print row[i] }' "$BACKUP/journal" >"$BACKUP/restore-order"
  while IFS='|' read -r kind target; do
    if [ "$target" = "$CONFIG" ]; then config_unmount || failed=1; fi
    case "$target" in "$MNT"/*) config_mount || { failed=1; continue; } ;; esac
    name=$(printf '%s' "$target" | sha256sum | awk '{print $1}')
    if [ "$kind" = absent ]; then
      rm -f "$target" || failed=1
    elif [ -b "$target" ]; then
      ro=$(blockdev --getro "$target")
      blockdev --setrw "$target" && dd if="$BACKUP/$name" of="$target" bs=4M conv=notrunc,fsync || failed=1
      [ "$ro" != 1 ] || blockdev --setro "$target" || failed=1
      [ "$(hash_file "$BACKUP/$name")" = "$(hash_file "$target")" ] || failed=1
    else
      cp "$BACKUP/$name" "$target" && sync || failed=1
      [ "$(hash_file "$BACKUP/$name")" = "$(hash_file "$target")" ] || failed=1
    fi
  done <"$BACKUP/restore-order"
  [ "$failed" = 0 ] || { printf 'Restore incomplete; backups: %s\n' "$BACKUP" >&2; return 1; }
}
cleanup() {
  status=$?
  trap - EXIT
  if [ "${LOCK_OWNED:-0}" = 1 ]; then
    while [ -d "$LOCK/command" ]; do
      child=$(cat "$LOCK/command/pid" 2>/dev/null || true)
      if [ -n "$child" ] && ! kill -0 "$child" 2>/dev/null; then
        rm -f "$LOCK/command/pid"
        rmdir "$LOCK/command" || status=1
        break
      fi
      sleep 1
    done
    if [ "${COMMITTED:-0}" != 1 ]; then rollback || status=1; fi
  fi
  [ -z "$WORK" ] || rm -rf "$WORK"
  if [ "${COMMAND_HELD:-0}" = 1 ]; then rm -f "$LOCK/command/pid"; rmdir "$LOCK/command" || status=1; fi
  if [ "${LOCK_OWNED:-0}" = 1 ]; then
    rm -f "$LOCK/pid" "$LOCK/token" "$LOCK/backup"
    rmdir "$LOCK" || status=1
  fi
  exit "$status"
}
acquire() {
  mkdir -p "$BASE"
  token=${EFI_MANAGER_TOKEN:-}
  if [ "${SESSION:-0}" != 1 ] && [ -n "$token" ]; then
    [ -f "$LOCK/token" ] && [ "$(cat "$LOCK/token")" = "$token" ] || die 'Operation session expired'
    kill -0 "$(cat "$LOCK/pid")" 2>/dev/null || die 'Operation session ended'
    BACKUP=$(cat "$LOCK/backup")
    mkdir "$LOCK/command" 2>/dev/null || die 'Another command is running'
    COMMAND_HELD=1
    printf '%s\n' "$$" >"$LOCK/command/pid"
  else
    mkdir "$LOCK" 2>/dev/null || die 'Another operation is running'
    LOCK_OWNED=1
    trap cleanup EXIT
    printf '%s\n' "$$" >"$LOCK/pid"
    printf '%s\n' "$token" >"$LOCK/token"
    BACKUP=$BASE/backups/$(date +%Y%m%d-%H%M%S)-$$
    mkdir -p "$BACKUP"
    printf '%s\n' "$BACKUP" >"$LOCK/backup"
    for module_lock in /data/adb/modules/fake_bl_efisp/tmp/flash.lock /data/adb/modules/gbl_root_hawi/tmp/flash.lock; do
      [ ! -e "$module_lock" ] || die 'Module operation is running'
    done
  fi
  trap cleanup EXIT
  trap 'exit 1' HUP INT TERM
  WORK=$(mktemp -d "$BASE/work.XXXXXX")
}
backup_file() (
  target=$1
  mkdir -p "$BACKUP"
  touch "$BACKUP/journal"
  grep -F -x -q "file|$target" "$BACKUP/journal" && return 0
  grep -F -x -q "absent|$target" "$BACKUP/journal" && return 0
  if [ -e "$target" ]; then
    name=$(printf '%s' "$target" | sha256sum | awk '{print $1}')
    cp "$target" "$BACKUP/$name"
    [ "$(hash_file "$target")" = "$(hash_file "$BACKUP/$name")" ] || die 'Backup verification failed'
    printf 'file|%s\n' "$target" >>"$BACKUP/journal"
  else
    printf 'absent|%s\n' "$target" >>"$BACKUP/journal"
  fi
  sync
)
put() (
  src=$1 dst=$2
  case "$dst" in "$DEST"/* | "$MNT"/* | /mnt/vendor/qmcs/EFI/Boot/*.efi) ;; *) die 'Invalid destination' ;; esac
  case "$dst" in *'/../'* | *'/./'* | *'|'* | *'
'*) die 'Invalid destination' ;; esac
  case "$dst" in "$MNT"/*) config_mounted || die 'Configuration is not mounted' ;; esac
  parent=${dst%/*}
  while [ -n "$parent" ] && [ "$parent" != / ]; do [ ! -L "$parent" ] || die 'Linked destination'; parent=${parent%/*}; done
  [ -f "$src" ] && [ ! -L "$dst" ] || die 'Invalid source or destination'
  if [ -f "$dst" ] && [ "$(hash_file "$src")" = "$(hash_file "$dst")" ]; then return 0; fi
  backup_file "$dst"
  mkdir -p "${dst%/*}"
  stage=$dst.manager-new-$$
  [ ! -e "$stage" ] && [ ! -L "$stage" ] || die 'Staging path is occupied'
  cp "$src" "$stage" && chmod 0644 "$stage" && sync
  [ "$(hash_file "$src")" = "$(hash_file "$stage")" ] || die 'Staged file mismatch'
  mv -f "$stage" "$dst" && sync
  [ "$(hash_file "$src")" = "$(hash_file "$dst")" ] || die 'Installed file mismatch'
)
write_block() (
  src=$1 node=$2
  [ -b "$node" ] && [ -s "$src" ] || die 'Missing partition or image'
  size=$(stat -c %s "$src")
  [ "$size" -le "$(blockdev --getsize64 "$node")" ] || die 'Image exceeds partition size'
  backup_file "$node"
  old_ro=$(blockdev --getro "$node")
  case "$old_ro" in 0 | 1) ;; *) exit 1 ;; esac
  trap 'if [ "$old_ro" = 1 ]; then blockdev --setro "$node"; fi' EXIT
  blockdev --setrw "$node"
  if ! dd if="$src" of="$node" bs=4M conv=notrunc,fsync; then
    restore=$(printf '%s' "$node" | sha256sum | awk '{print $1}')
    dd if="$BACKUP/$restore" of="$node" bs=4M conv=notrunc,fsync || die 'Write and restore both failed; backup retained'
    die 'Write failed and partition restored'
  fi
  dd if="$node" of="$WORK/readback.img" bs=4096 count=$(( (size + 4095) / 4096 )) 2>/dev/null
  head -c "$size" "$WORK/readback.img" >"$WORK/prefix.img"
  if [ "$(hash_file "$src")" != "$(hash_file "$WORK/prefix.img")" ]; then
    restore=$(printf '%s' "$node" | sha256sum | awk '{print $1}')
    dd if="$BACKUP/$restore" of="$node" bs=4M conv=notrunc,fsync || die 'Readback and restore both failed; backup retained'
    die 'Readback failed and partition restored'
  fi
)
menu_mount() {
  [ "$PLATFORM" = hawi ] || return 0
  [ -b "$BY/qmcs" ] || die 'qmcs partition is missing'
  mkdir -p /mnt/vendor/qmcs
  if ! awk '$2 == "/mnt/vendor/qmcs" { found=1 } END { exit !found }' /proc/mounts; then
    mount -t vfat -o rw "$BY/qmcs" /mnt/vendor/qmcs
  fi
  real=$(readlink -f "$BY/qmcs")
  source=$(awk '$2 == "/mnt/vendor/qmcs" && $3 == "vfat" && $4 ~ /(^|,)rw(,|$)/ { print $1 }' /proc/mounts)
  [ "$(readlink -f "$source")" = "$real" ] || die 'qmcs mount does not match partition'
  geometry=$("$BINDIR/hawi_image" geometry "$BY/qmcs")
  case "$geometry" in '' | *[!0-9\ ]*) die 'Invalid qmcs geometry' ;; esac
  set -- $geometry
  [ "$#" = 4 ] && [ "$1" = "$(blockdev --getss "$BY/qmcs")" ] && [ "$4" -le "$(blockdev --getsize64 "$BY/qmcs")" ] || die 'qmcs geometry mismatch'
  [ "$2 $3" = "$(stat -f -c '%S %b' /mnt/vendor/qmcs)" ] || die 'qmcs filesystem mismatch'
}
config_mounted() {
  rows=$(awk -v point="$MNT" '$2 == point { n++ } END { print n+0 }' /proc/mounts)
  [ "$rows" != 0 ] || return 1
  [ "$rows" = 1 ] || die 'Duplicate configuration mount'
  source=$(awk -v point="$MNT" '$2 == point && $3 == "vfat" && $4 ~ /(^|,)rw(,|$)/ { print $1 }' /proc/mounts)
  [ -n "$source" ] || die 'Configuration mount is not writable vfat'
  real=$(readlink -f "$source")
  backing=/sys/class/block/${real##*/}/loop/backing_file
  [ -f "$backing" ] && [ "$(readlink -f "$(cat "$backing")")" = "$(readlink -f "$CONFIG")" ] || die 'Configuration mount belongs to another image'
}
config_init() {
  if [ -e "$CONFIG" ]; then
    "$BINDIR/hawi_image" check-settings "$CONFIG" || die 'Existing configuration is invalid; original retained'
    return 0
  fi
  "$BINDIR/hawi_image" settings "$WORK/settings.fat"
  put "$WORK/settings.fat" "$CONFIG"
}
config_mount() {
  [ ! -L "$CONFIG" ] && [ -f "$CONFIG" ] || die 'Configuration file is missing'
  if config_mounted; then return 0; fi
  "$BINDIR/hawi_image" check-settings "$CONFIG" || die 'Configuration is invalid; original retained'
  mkdir -p "$MNT"
  loop=$(losetup -f)
  losetup "$loop" "$CONFIG"
  if ! mount -t vfat -o rw,sync "$loop" "$MNT"; then losetup -d "$loop"; die 'Cannot mount configuration'; fi
  if ! config_mounted; then umount "$MNT"; losetup -d "$loop"; die 'Configuration mount verification failed'; fi
}
config_unmount() {
  if ! config_mounted; then return 0; fi
  source=$(awk -v point="$MNT" '$2 == point { print $1 }' /proc/mounts)
  sync
  umount "$MNT"
  losetup -d "$source"
}
patch_loader() {
  input=$1 output=$2 owner=${3:-0}
  case "$owner" in '' | *[!0-9]*) die 'Invalid owner' ;; esac
  mkdir "$WORK/extract"
  "$BINDIR/extractfv" -o "$WORK/extract" -v "$input"
  "$BINDIR/patch_abl" "$WORK/extract/LinuxLoader.efi" "$WORK/patched.efi"
  [ -s "$WORK/patched.efi" ] || die 'No patched loader was produced'
  cp "$WORK/patched.efi" "$output"
  chown "$owner:$owner" "$output"
  chmod 0600 "$output"
}
prepare_entry() {
  if [ ! -s "$DEST/MENU.ID" ]; then
    cat /proc/sys/kernel/random/uuid >"$WORK/MENU.ID"
    put "$WORK/MENU.ID" "$DEST/MENU.ID"
  fi
  [ "$PLATFORM" = hawi ] || return 0
  menu_mount
  current=$(slot)
  "$BINDIR/hawi_ta" "$BY/uefisecapp$current" "$WORK/uefisecapp.img"
  write_block "$WORK/uefisecapp.img" "$BY/uefisecapp$current"
}
update_components() {
  if [ "$PLATFORM" = hawi ]; then
    menu_mount
    put "$ROOT/BDS.efi" /mnt/vendor/qmcs/EFI/Boot/bds.efi
    for suffix in _a _b; do
      [ -b "$BY/uefisecapp$suffix" ] || continue
      reference=$("$BINDIR/hawi_ta" --menu-path "$BY/uefisecapp$suffix")
      if [ "$reference" = legacy ]; then put "$ROOT/BDS.efi" /mnt/vendor/qmcs/EFI/Boot/BootMenu.efi; fi
    done
  else
    write_block "$ROOT/BDS.efi" "$BY/efisp"
  fi
  staged=${EFI_MANAGER_COMPONENTS:-$ROOT}
  for name in RebootTools BLTools ArbTools; do put "$staged/efisp/tools/$name.efi" "$DEST/tools/$name.efi"; done
  put "$staged/secure_fastboot.efi" "$DEST/secure_fastboot.efi"
  if [ ! -s "$DEST/MENU.ID" ]; then
    cat /proc/sys/kernel/random/uuid >"$WORK/MENU.ID"
    put "$WORK/MENU.ID" "$DEST/MENU.ID"
  fi
  if [ ! -s "$DEST/BOOTENTRIES" ]; then put "$ROOT/efisp/BOOTENTRIES" "$DEST/BOOTENTRIES"; fi
  if [ ! -s "$DEST/tools/ENTRIES" ]; then put "$ROOT/efisp/tools/ENTRIES" "$DEST/tools/ENTRIES"; fi
}
components_match() {
  if [ "$PLATFORM" = hawi ]; then
    cmp -s "$ROOT/BDS.efi" /mnt/vendor/qmcs/EFI/Boot/bds.efi
  else
    size=$(stat -c %s "$ROOT/BDS.efi")
    dd if="$BY/efisp" of="$WORK/bds.img" bs=4096 count=$(( (size + 4095) / 4096 )) 2>/dev/null
    head -c "$size" "$WORK/bds.img" >"$WORK/prefix.img"
    cmp -s "$ROOT/BDS.efi" "$WORK/prefix.img"
  fi
}
install_loader() {
  [ -s "$1" ] && [ "$(dd if="$1" bs=2 count=1 2>/dev/null)" = MZ ] || die 'Invalid EFI image'
  if [ -f "$DEST/boot.efi" ] && [ "$(hash_file "$1")" = "$(hash_file "$DEST/boot.efi")" ]; then return 0; fi
  if [ -f "$DEST/boot.efi" ]; then put "$DEST/boot.efi" "$DEST/boot_backup.efi"; fi
  put "$1" "$DEST/boot.efi"
}
install_abl() {
  [ "$PLATFORM" = canoe ] || die 'ABL replacement is not applicable to Hawi'
  current=$(slot)
  patch_loader "$1" "$WORK/abl-probe.efi" 0 >"$WORK/probe.log" 2>&1
  grep -q 'Warning: Failed to patch ABL GBL' "$WORK/probe.log" && die 'Image cannot load efisp'
  [ "$(stat -c %s "$1")" -le "$(blockdev --getsize64 "$BY/abl$current")" ] || die 'ABL exceeds partition size'
  write_block "$1" "$BY/abl$current"
}
fetch_abl() {
  [ "$PLATFORM" = canoe ] || die 'ABL replacement is not applicable to Hawi'
  output=$1 owner=$2 mode=${3:-auto}
  case "$owner" in '' | *[!0-9]*) die 'Invalid owner' ;; esac
  . "$BINDIR/abl_repo.sh" || die 'Missing ABL repository helper'
  repo_source=$(abl_repo_fetch "$ROOT" "$WORK/repo-abl.img" 'https://raw.githubusercontent.com/cvhhji/gbl_root_canoe/main/ablrepo' "$mode") || die 'No matching verified ABL was found'
  cp "$WORK/repo-abl.img" "$output"
  chown "$owner:$owner" "$output"
  chmod 0600 "$output"
  printf '%s\n' "$repo_source"
}
ota_input() {
  current=$(slot)
  case "$current" in _a) target=_b ;; _b) target=_a ;; esac
  if [ "$PLATFORM" = hawi ]; then
    input=$BY/android_esp$target
    [ -b "$input" ] || input=$BY/abl$target
  else
    input=$BY/abl$target
    if [ -s "$DEST/boot.efi" ] && cmp -s "$BY/abl$current" "$input"; then die 'This OTA was already processed'; fi
  fi
  [ -b "$input" ] || die 'OTA loader partition missing'
  input_hash=$(hash_file "$input")
  marker=$BASE/ota-$PLATFORM-$target
  if [ -f "$marker" ] && [ "$(cat "$marker")" = "$input_hash" ]; then die 'This OTA was already processed'; fi
}
ota_prepare() {
  ota_input
  patch_loader "$input" "$1" "${2:-0}"
  printf '%s\n' "$input_hash"
}
ota_install() {
  ota_input
  [ "$input_hash" = "$2" ] || die 'OTA source changed; no files written'
  install_loader "$1"
  update_components
  if [ "$PLATFORM" = hawi ]; then
    menu_mount
    "$BINDIR/hawi_ta" "$BY/uefisecapp$target" "$WORK/uefisecapp.img"
    write_block "$WORK/uefisecapp.img" "$BY/uefisecapp$target"
  else
    "$BINDIR/extractfv" -o "$WORK/probe" "$input"
    "$BINDIR/patch_abl" "$WORK/probe/LinuxLoader.efi" "$WORK/probe.efi" >"$WORK/probe.log" 2>&1
    if grep -q 'Warning: Failed to patch ABL GBL' "$WORK/probe.log"; then
      dd if="$BY/abl$current" of="$WORK/current-abl.img" bs=4M
      write_block "$WORK/current-abl.img" "$BY/abl$target"
    fi
  fi
  backup_file "$marker"
  printf '%s\n' "$input_hash" >"$marker"
  sync
}
[ "$(id -u)" = 0 ] || die 'Root permission is required'
platform_check
if [ "${1:-}" = platform-check ]; then printf '%s\n' "$PLATFORM"; exit 0; fi
if [ "${1:-}" = session ]; then
  SESSION=1
  acquire
  printf 'READY\n'
  if IFS= read -r action && [ "$action" = COMMIT ]; then COMMITTED=1; fi
  exit 0
fi
persist_check
acquire
command=$1
shift
case "$command" in
  legacy-records)
    if [ "$PLATFORM" = hawi ]; then
      config_mounted || exit 1
      cat "$MNT/SETTINGS.BIN"
    else
      size=$(blockdev --getsize64 "$BY/efisp")
      [ "$size" -ge 1048576 ] || exit 1
      dd if="$BY/efisp" bs=512 skip=$(( size / 512 - 6 )) count=6 2>/dev/null
    fi
    ;;
  config-status) config_mounted ;;
  config-init) config_init ;;
  config-mount) config_mount ;;
  config-unmount) config_unmount ;;
  patch-loader) patch_loader "$@" ;;
  prepare-entry) prepare_entry ;;
  update-components) update_components ;;
  components-match) components_match ;;
  install-loader) install_loader "$1" ;;
  install-abl) install_abl "$1" ;;
  fetch-abl) fetch_abl "$@" ;;
  ota-prepare) ota_prepare "$@" ;;
  ota-install) ota_install "$@" ;;
  remove)
    case "$1" in "$DEST"/* | "$MNT"/*) ;; *) die 'Invalid deletion' ;; esac
    case "$1" in *'/../'* | *'/./'* | *'|'* | *'
'*) die 'Invalid deletion' ;; esac
    case "$1" in "$MNT"/*) config_mounted || die 'Configuration is not mounted' ;; esac
    backup_file "$1"
    rm -f "$1"
    sync
    ;;
  rename)
    case "$1:$2" in "$DEST"/*.efi:"$DEST"/*.efi) ;; *) die 'Invalid rename' ;; esac
    put "$1" "$2"
    backup_file "$1"
    rm "$1"
    sync
    ;;
  put) put "$1" "$2" ;;
  patch-partitions)
    case "$1:$2" in 1:0 | 0:1 | 1:1) ;; *) die 'No partition selected' ;; esac
    current=$(slot)
    [ "$1" != 1 ] || backup_file "$BY/init_boot$current"
    [ "$2" != 1 ] || backup_file "$BY/vendor_boot$current"
    sh "$BINDIR/bl_flasher.sh" patch "first_stage=$1,vendor_boot=$2"
    state=$(cat "$ROOT/tmp/state")
    cat "$ROOT/tmp/flash.log"
    [ "$state" = success ] || die 'Partition patch failed'
    ;;
  *) die 'Unknown operation' ;;
esac

COMMITTED=1
