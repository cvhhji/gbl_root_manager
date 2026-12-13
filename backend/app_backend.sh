#!/system/bin/sh
set -eu
umask 077
ROOT=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
export MODDIR=$ROOT MODPATH=$ROOT BINDIR=$ROOT/bin
. "$BINDIR/device_check.sh" || exit 1
BASE=$(CDPATH= cd -- "$ROOT/../../.." && pwd)
PERSIST=/mnt/vendor/persist
DEST=$PERSIST/efisp
CONFIG=$DEST/settings.fat
MNT=$BASE/config
BY=/dev/block/by-name
LOCK=/dev/gbl-root-operation.lock
WORK=
die() { printf '%s\n' "$*" >&2; exit 1; }
trace() { printf '[%s][%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$PLATFORM" "$*"; }
hash_file() { sha256sum "$1" | awk '{print $1}'; }
image_bytes() { if [ -b "$1" ]; then blockdev --getsize64 "$1"; else stat -c %s "$1"; fi; }
slot() { case "$(getprop ro.boot.slot_suffix)" in _a) echo _a ;; _b) echo _b ;; *) die 'Cannot determine current slot' ;; esac; }
vendor_boot_supported() { gbl_vendor_boot_supported; }

app_output_dir() {
  output_dir=$1 owner=$2
  case "$owner" in '' | *[!0-9]*) die 'Invalid output owner' ;; esac
  [ "$owner" -ge 10000 ] || die 'Invalid output owner'
  files_root=$(readlink -f "/data/user/$((owner / 100000))/com.gbl.canoe.hawi/files")
  [ -n "$files_root" ] && [ -d "$output_dir" ] && [ ! -L "$output_dir" ] || die 'Invalid image output directory'
  case "${output_dir##*/}" in patched-images-* | original-images-*) ;; *) die 'Invalid image output directory' ;; esac
  [ "$(readlink -f "$output_dir")" = "$files_root/${output_dir##*/}" ] || die 'Invalid image output directory'
  [ "$(stat -c %u "$output_dir")" = "$owner" ] || die 'Invalid output directory owner'
}
save_original() (
  [ -n "${EFI_MANAGER_BACKUP_DIR:-}" ] || return 0
  name=$1 source=$2
  case "$name" in init_boot_[ab].img | vendor_boot_[ab].img | abl_[ab].img | android_esp_[ab].img | uefisecapp_[ab].img | efisp.img) ;; *) die 'Invalid original image name' ;; esac
  app_output_dir "$EFI_MANAGER_BACKUP_DIR" "${EFI_MANAGER_BACKUP_OWNER:-}"
  destination=$output_dir/$name
  [ ! -L "$destination" ] || die 'Linked original image'
  [ ! -f "$destination" ] || return 0
  [ -f "$source" ] || [ -b "$source" ] || die 'Original image is missing'
  before=$(hash_file "$source")
  (set -C; cat "$source" >"$destination") || die 'Cannot create original image copy'
  [ "$before" = "$(hash_file "$destination")" ] && [ "$before" = "$(hash_file "$source")" ] || die 'Original image changed during backup'
  chmod 0600 "$destination"
  chown "$owner:$owner" "$destination"
  trace "Original image prepared: $name, sha256=$before"
)
platform_check() {
  PLATFORM=$(cat "$ROOT/PLATFORM")
  case "$PLATFORM" in canoe | hawi) ;; *) die 'Component platform mismatch' ;; esac
  gbl_platform "$PLATFORM" >/dev/null || die 'Unsupported chip platform or component platform mismatch'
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
    restore_failed=0
    if [ "${COMMITTED:-0}" != 1 ]; then rollback || { status=1; restore_failed=1; }; fi
    if [ "$restore_failed" = 0 ] && [ -n "${BACKUP:-}" ]; then
      case "$BACKUP" in "$BASE"/transactions/*) [ ! -L "$BACKUP" ] && rm -rf -- "$BACKUP" || status=1 ;; *) status=1 ;; esac
    fi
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
    BACKUP=$BASE/transactions/$(date +%Y%m%d-%H%M%S)-$$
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
    trace "Backup: $target -> $BACKUP/$name"
    cp "$target" "$BACKUP/$name"
    [ "$(hash_file "$target")" = "$(hash_file "$BACKUP/$name")" ] || die 'Backup verification failed'
    printf 'file|%s\n' "$target" >>"$BACKUP/journal"
    if [ -b "$target" ]; then save_original "${target##*/}.img" "$BACKUP/$name"; fi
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
  trace "Deploy: $dst, source_sha256=$(hash_file "$src")"
  backup_file "$dst"
  mkdir -p "${dst%/*}"
  stage=$dst.manager-new-$$
  [ ! -e "$stage" ] && [ ! -L "$stage" ] || die 'Staging path is occupied'
  cp "$src" "$stage" && chmod 0644 "$stage" && sync
  [ "$(hash_file "$src")" = "$(hash_file "$stage")" ] || die 'Staged file mismatch'
  mv -f "$stage" "$dst" && sync
  [ "$(hash_file "$src")" = "$(hash_file "$dst")" ] || die 'Installed file mismatch'
  trace "File readback verified: $dst"
)
write_block() (
  src=$1 node=$2
  [ -b "$node" ] && [ -s "$src" ] || die 'Missing partition or image'
  size=$(stat -c %s "$src")
  [ "$size" -le "$(blockdev --getsize64 "$node")" ] || die 'Image exceeds partition size'
  trace "Partition write: $node, bytes=$size, source_sha256=$(hash_file "$src")"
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
  trace "Partition readback verified: $node"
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
    if ! "$BINDIR/hawi_image" check-settings "$CONFIG"; then
      config_unmount
      "$BINDIR/hawi_image" repair-settings "$CONFIG" "$WORK/settings-upgraded.fat" || die 'Existing configuration cannot be repaired; original retained'
      "$BINDIR/hawi_image" check-settings "$WORK/settings-upgraded.fat" || die 'Repaired configuration is invalid; original retained'
      put "$WORK/settings-upgraded.fat" "$CONFIG"
      trace 'Missing settings records restored; existing menu files preserved'
    fi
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
  mount -t vfat -o rw,sync,loop "$CONFIG" "$MNT" || die 'Cannot mount configuration'
  if ! config_mounted; then umount "$MNT"; die 'Configuration mount verification failed'; fi
}
config_unmount() {
  if ! config_mounted; then return 0; fi
  source=$(awk -v point="$MNT" '$2 == point { print $1 }' /proc/mounts)
  sync
  umount "$MNT"
  backing=/sys/class/block/${source##*/}/loop/backing_file
  if [ -f "$backing" ]; then
    [ "$(readlink -f "$(cat "$backing")")" = "$(readlink -f "$CONFIG")" ] || die 'Configuration loop belongs to another image'
    losetup -d "$source"
  fi
}
preserve_language() (
  [ "$PLATFORM" = canoe ] || return 0
  config_mounted || die 'Configuration is not mounted'
  saved=$(dd if="$MNT/SETTINGS.BIN" bs=1024 count=1 2>/dev/null | tr -d '\000\r\n')
  [ -z "$saved" ] || return 0
  size=$(blockdev --getsize64 "$BY/efisp")
  [ "$size" -ge 1048576 ] && [ "$((size % 512))" = 0 ] || die 'Invalid efisp size'
  saved=$(dd if="$BY/efisp" bs=512 skip=$((size / 512 - 6)) count=2 2>/dev/null | tr -d '\000\r\n')
  case "$saved" in
    'SFBL2|zh|'*) [ "${#saved}" = 45 ] || return 0; record='SFBL3|zh' ;;
    'SFBL2|en|'*) [ "${#saved}" = 45 ] || return 0; record='SFBL3|en' ;;
    'SFBL3|zh' | 'SFBL3|en') record=$saved ;;
    *) return 0 ;;
  esac
  cat "$MNT/SETTINGS.BIN" >"$WORK/language-records.bin"
  dd if=/dev/zero of="$WORK/language-slot.bin" bs=1024 count=1 2>/dev/null
  printf '%s' "$record" | dd of="$WORK/language-slot.bin" conv=notrunc 2>/dev/null
  dd if="$WORK/language-slot.bin" of="$WORK/language-records.bin" bs=1024 count=1 conv=notrunc 2>/dev/null
  put "$WORK/language-records.bin" "$MNT/SETTINGS.BIN"
  trace 'Legacy menu language moved to settings.fat'
)
patch_loader() {
  input=$1 output=$2 owner=${3:-0}
  case "$owner" in '' | *[!0-9]*) die 'Invalid owner' ;; esac
  if [ -b "$input" ]; then save_original "${input##*/}.img" "$input"; fi
  trace "Loader input: $input, bytes=$(image_bytes "$input"), sha256=$(hash_file "$input")"
  mkdir "$WORK/extract"
  "$BINDIR/extractfv" -o "$WORK/extract" -v "$input"
  trace "Extracted LinuxLoader.efi: bytes=$(stat -c %s "$WORK/extract/LinuxLoader.efi"), sha256=$(hash_file "$WORK/extract/LinuxLoader.efi")"
  "$BINDIR/patch_abl" "$WORK/extract/LinuxLoader.efi" "$WORK/patched.efi"
  [ -s "$WORK/patched.efi" ] || die 'No patched loader was produced'
  trace "Patched boot.efi: bytes=$(stat -c %s "$WORK/patched.efi"), sha256=$(hash_file "$WORK/patched.efi")"
  cp "$WORK/patched.efi" "$output"
  chown "$owner:$owner" "$output"
  chmod 0600 "$output"
}
inspect() {
  printf 'model=%s\nsoc=%s\nfirmware=%s\nslot=%s\n' "$(getprop ro.product.model)" "$(getprop ro.soc.model)" "$(getprop ro.build.version.incremental)" "$(slot)"
  if vendor_boot_supported; then printf 'vendor_boot_supported=1\n'; else printf 'vendor_boot_supported=0\n'; fi
  for name in boot.efi boot_backup.efi settings.fat MENU.ID; do
    if [ -s "$DEST/$name" ]; then printf '%s=1\n' "$name"; else printf '%s=0\n' "$name"; fi
  done
  if [ "$PLATFORM" = hawi ]; then
    menu_mount
    if [ -s /mnt/vendor/qmcs/EFI/Boot/bds.efi ] || [ -s /mnt/vendor/qmcs/EFI/Boot/BootMenu.efi ]; then printf 'menu=1\n'; else printf 'menu=0\n'; fi
    "$BINDIR/hawi_ta" --menu-path "$BY/uefisecapp$(slot)" 2>/dev/null | sed 's/^/entry=/' || true
  else
    if [ "$(dd if="$BY/efisp" bs=2 count=1 2>/dev/null)" = MZ ]; then printf 'menu=1\n'; else printf 'menu=0\n'; fi
  fi
}
app_patch_input() (
  input=$1 owner=$2 name=$3
  case "$owner" in '' | *[!0-9]*) die 'Invalid input owner' ;; esac
  [ "$owner" -ge 10000 ] || die 'Invalid input owner'
  files_root=$(readlink -f "/data/user/$((owner / 100000))/com.gbl.canoe.hawi/files")
  [ -f "$input" ] && [ ! -L "$input" ] && [ ! -L "$files_root/bin" ] || die 'Invalid imported image'
  case "$name:${input##*/}" in init_boot:image-init-*.img | vendor_boot:image-vendor-*.img) ;; *) die 'Invalid imported image name' ;; esac
  [ "$(readlink -f "$input")" = "$files_root/bin/${input##*/}" ] || die 'Invalid imported image path'
  [ "$(stat -c %u "$input")" = "$owner" ] || die 'Invalid imported image owner'
  case "$name" in init_boot) magic='ANDROID!' limit=67108864 ;; vendor_boot) magic=VNDRBOOT limit=268435456 ;; *) die 'Invalid imported image type' ;; esac
  size=$(stat -c %s "$input")
  [ "$size" -ge 4096 ] && [ "$size" -le "$limit" ] || die 'Invalid imported image size'
  [ "$(dd if="$input" bs=8 count=1 2>/dev/null)" = "$magic" ] || die 'Invalid imported image header'
)
patch_partitions() (
  [ "$#" -le 6 ] || die 'Imported images must use patch-images'
  first=$1 vendor=$2 target=${3:-$(slot)} preview=${4:-0}
  case "$first:$vendor:$preview" in 1:0:0 | 0:1:0 | 1:1:0 | 1:0:1 | 0:1:1 | 1:1:1) ;; *) die 'Invalid patch options' ;; esac
  case "$target" in _a | _b) ;; *) die 'Invalid target slot' ;; esac
  if [ "$vendor" = 1 ]; then vendor_boot_supported || die 'vendor_boot patch is only available on OnePlus devices'; fi
  if [ "$preview" = 1 ]; then
    app_output_dir "${5:-}" "${6:-}"
  fi
  trace "Partition patches: target=$target, first-stage=$first, vendor_boot=$vendor, preview=$preview"
  cd "$WORK" || die 'Cannot enter image workspace'
  for name in init_boot vendor_boot; do
    case "$name:$first:$vendor" in init_boot:0:* | vendor_boot:*:0) continue ;; esac
    node=$BY/$name$target
    case "$name" in
      init_boot) action=patch_first_stage feature='first-stage (init_boot)' ;;
      vendor_boot) action=patch_vendor feature='oplus_secure_guard_new (vendor_boot)' ;;
    esac
    [ -b "$node" ] || die "Missing $name$target partition"
    dd if="$node" of="$WORK/$name-original.img" bs=4M
    before=$(hash_file "$node")
    [ "$before" = "$(hash_file "$WORK/$name-original.img")" ] || die 'Partition changed during preparation'
    save_original "$name$target.img" "$WORK/$name-original.img"
    cp "$WORK/$name-original.img" "$WORK/$name.img"
    trace "Patch source: $feature, partition=$node, sha256=$before"
    "$BINDIR/patch_tools" "$action" "$WORK/$name.img" "$WORK/$name-patched.img" || die "Cannot patch $feature"
    [ "$before" = "$(hash_file "$node")" ] || die 'Partition changed during patching'
    if [ "$preview" = 1 ]; then
      output=$output_dir/$name$target.img
      (set -C; cat "$WORK/$name-patched.img" >"$output") || die 'Cannot create image output without overwriting'
      [ "$(hash_file "$WORK/$name-patched.img")" = "$(hash_file "$output")" ] || die 'Generated image mismatch'
      chmod 0600 "$output"
      chown "$owner:$owner" "$output"
      trace "Generated image: $name$target.img, sha256=$(hash_file "$output")"
    else
      write_block "$WORK/$name-patched.img" "$node"
      printf 'Patched and verified: %s%s\n' "$name" "$target"
    fi
  done
)
patch_images() (
  [ "$#" = 6 ] || die 'Invalid imported image arguments'
  first=$1 vendor=$2 init_input=$5 vendor_input=$6
  case "$first:$vendor" in 1:0 | 0:1 | 1:1) ;; *) die 'Invalid imported image options' ;; esac
  if [ "$vendor" = 1 ]; then vendor_boot_supported || die 'vendor_boot patch is only available on OnePlus devices'; fi
  app_output_dir "$3" "$4"
  if [ "$first" = 1 ]; then app_patch_input "$init_input" "$owner" init_boot || die 'Imported init_boot validation failed'; fi
  if [ "$vendor" = 1 ]; then app_patch_input "$vendor_input" "$owner" vendor_boot || die 'Imported vendor_boot validation failed'; fi
  trace "Imported image patches: first-stage=$first, vendor_boot=$vendor"
  cd "$WORK" || die 'Cannot enter image workspace'
  for name in init_boot vendor_boot; do
    case "$name:$first:$vendor" in init_boot:0:* | vendor_boot:*:0) continue ;; esac
    case "$name" in
      init_boot) action=patch_first_stage input=$init_input feature='first-stage (init_boot)' ;;
      vendor_boot) action=patch_vendor input=$vendor_input feature='oplus_secure_guard_new (vendor_boot)' ;;
    esac
    before=$(hash_file "$input")
    cp "$input" "$WORK/$name.img"
    [ "$before" = "$(hash_file "$WORK/$name.img")" ] && [ "$before" = "$(hash_file "$input")" ] || die 'Imported image changed during preparation'
    trace "Patch source: $feature, imported=$input, sha256=$before"
    "$BINDIR/patch_tools" "$action" "$WORK/$name.img" "$WORK/$name-patched.img" || die "Cannot patch $feature"
    [ "$before" = "$(hash_file "$input")" ] || die 'Imported image changed during patching'
    output=$output_dir/$name.img
    (set -C; cat "$WORK/$name-patched.img" >"$output") || die 'Cannot create image output without overwriting'
    [ "$(hash_file "$WORK/$name-patched.img")" = "$(hash_file "$output")" ] || die 'Generated image mismatch'
    chmod 0600 "$output"
    chown "$owner:$owner" "$output"
    trace "Generated image: $name.img, sha256=$(hash_file "$output")"
  done
)
prepare_entry() {
  if [ ! -s "$DEST/MENU.ID" ]; then
    cat /proc/sys/kernel/random/uuid >"$WORK/MENU.ID"
    put "$WORK/MENU.ID" "$DEST/MENU.ID"
  fi
  [ "$PLATFORM" = hawi ] || return 0
  menu_mount
  [ -s /mnt/vendor/qmcs/EFI/Boot/bds.efi ] || die 'Install the boot menu before patching the entry'
  current=$(slot)
  trace "Patching UefiSecApp: target=$current, sha256=$(hash_file "$BY/uefisecapp$current")"
  "$BINDIR/hawi_ta" "$BY/uefisecapp$current" "$WORK/uefisecapp.img"
  write_block "$WORK/uefisecapp.img" "$BY/uefisecapp$current"
}
remove_obsolete() {
  for file in "$DEST/secure_fastboot.efi" "$DEST/.ota-hawi_a" "$DEST/.ota-hawi_b" "$BASE/ota-hawi-_a" "$BASE/ota-hawi-_b"; do
    [ -e "$file" ] || continue
    backup_file "$file"
    rm -f "$file"
  done
  if [ "$PLATFORM" = hawi ]; then
    for file in "$DEST/DRIVER.LIST" "$DEST/MemPatchDrv.efi" /mnt/vendor/qmcs/EFI/Boot/DRIVER.LIST /mnt/vendor/qmcs/EFI/Boot/MemPatchDrv.efi; do
      [ -e "$file" ] || continue
      backup_file "$file"
      rm -f "$file"
    done
  fi
}
update_components() {
  config_init
  config_mount
  preserve_language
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
  for name in RebootTools BLTools ArbTools; do put "$ROOT/efisp/tools/$name.efi" "$DEST/tools/$name.efi"; done
  remove_obsolete
  if [ ! -s "$DEST/MENU.ID" ]; then
    cat /proc/sys/kernel/random/uuid >"$WORK/MENU.ID"
    put "$WORK/MENU.ID" "$DEST/MENU.ID"
  fi
  if [ ! -s "$DEST/BOOTENTRIES" ]; then put "$ROOT/efisp/BOOTENTRIES" "$DEST/BOOTENTRIES"; fi
  if [ ! -s "$DEST/tools/ENTRIES" ]; then put "$ROOT/efisp/tools/ENTRIES" "$DEST/tools/ENTRIES"; fi
}

install_loader() {
  [ -s "$1" ] && [ "$(dd if="$1" bs=2 count=1 2>/dev/null)" = MZ ] || die 'Invalid EFI image'
  if [ -f "$DEST/boot.efi" ] && ! cmp -s "$1" "$DEST/boot.efi"; then put "$DEST/boot.efi" "$DEST/boot_backup.efi"; fi
  put "$1" "$DEST/boot.efi"
}
check_abl() (
  [ "$PLATFORM" = canoe ] || die 'ABL replacement is not applicable to Hawi'
  . "$BINDIR/abl_repo.sh" || die 'Missing ABL repository helper'
  product=$(abl_repo_match "$ROOT" "$1" 'https://raw.githubusercontent.com/cvhhji/gbl_root_canoe/main/ablrepo') || die 'ABL device model mismatch or unverified image'
  patch_loader "$1" "$WORK/abl-probe.efi" 0 >"$WORK/probe.log" 2>&1
  grep -q 'Warning: Failed to patch ABL GBL' "$WORK/probe.log" && die 'Image cannot load efisp'
  trace "ABL model verified: product=$product, sha256=$(hash_file "$1")"
)
loader_has_entry() (
  probe_dir=$(mktemp -d "$WORK/entry-probe.XXXXXX") || exit 1
  "$BINDIR/extractfv" -o "$probe_dir/extract" "$1" >"$probe_dir/log" 2>&1 || exit 1
  "$BINDIR/patch_abl" "$probe_dir/extract/LinuxLoader.efi" "$probe_dir/boot.efi" >>"$probe_dir/log" 2>&1 || exit 1
  [ -s "$probe_dir/boot.efi" ] || exit 1
  if grep -q 'Warning: Failed to patch ABL GBL' "$probe_dir/log"; then exit 2; fi
)
ota_abl_source() {
  ota_abl=
  if loader_has_entry "$input"; then return 0; else entry_status=$?; fi
  [ "$entry_status" = 2 ] || die 'Cannot inspect target ABL'
  current_hash=$(hash_file "$BY/abl$current")
  dd if="$BY/abl$current" of="$WORK/current-abl.img" bs=4M
  [ "$current_hash" = "$(hash_file "$WORK/current-abl.img")" ] &&
    [ "$current_hash" = "$(hash_file "$BY/abl$current")" ] || die 'Current ABL changed during preparation'
  if loader_has_entry "$WORK/current-abl.img"; then
    ota_abl=$WORK/current-abl.img
    trace 'OTA ABL source: verified current slot'
    return 0
  else entry_status=$?; fi
  [ "$entry_status" = 2 ] || die 'Cannot inspect current ABL'
  . "$BINDIR/abl_repo.sh" || die 'Missing ABL repository helper'
  abl_repo_fetch "$ROOT" "$WORK/ota-abl.img" 'https://raw.githubusercontent.com/cvhhji/gbl_root_canoe/main/ablrepo' >/dev/null || die 'No matching verified ABL was found'
  check_abl "$WORK/ota-abl.img"
  ota_abl=$WORK/ota-abl.img
  trace 'OTA ABL source: matching device image'
}
install_abl() {
  [ "$PLATFORM" = canoe ] || die 'ABL replacement is not applicable to Hawi'
  current=$(slot)
  [ -f "$1" ] && [ ! -L "$1" ] || die 'Invalid ABL image'
  original_hash=$(hash_file "$1")
  cp "$1" "$WORK/abl-candidate.img"
  [ "$original_hash" = "$(hash_file "$WORK/abl-candidate.img")" ] || die 'ABL changed during preparation'
  check_abl "$WORK/abl-candidate.img"
  [ "$original_hash" = "$(hash_file "$1")" ] || die 'ABL changed during preparation'
  write_block "$WORK/abl-candidate.img" "$BY/abl$current"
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
  fi
  [ -b "$input" ] || die 'OTA loader partition missing'
  input_hash=$(hash_file "$input")
  trace "OTA loader source: target=$target, sha256=$input_hash"
  if [ "$PLATFORM" = canoe ] && [ -s "$DEST/boot.efi" ]; then
    marker=$DEST/.ota-canoe-$target
    if [ -f "$marker" ] && [ "$(awk -F '|' '$1 == "v2" && NF == 3 && $2 != $3 { print $3 }' "$marker")" = "$input_hash" ]; then
      die 'Canoe OTA already processed: target ABL is the recorded replacement'
    fi
    if cmp -s "$BY/abl$current" "$input"; then
      "$BINDIR/extractfv" -o "$WORK/duplicate-probe" "$input"
      "$BINDIR/patch_abl" "$WORK/duplicate-probe/LinuxLoader.efi" "$WORK/duplicate-probe.efi" >"$WORK/duplicate-probe.log" 2>&1
      if ! grep -q 'Warning: Failed to patch ABL GBL' "$WORK/duplicate-probe.log"; then
        die 'Canoe OTA already processed: both slots contain the efisp entry ABL'
      fi
    fi
  fi
}
ota_prepare() {
  ota_input
  patch_loader "$input" "$1" "${2:-0}"
  printf '%s\n' "$input_hash"
}
ota_install() {
  ota_input
  [ "$input_hash" = "$2" ] || die 'OTA source changed; no files written'
  if [ "$PLATFORM" = canoe ]; then ota_abl_source; fi
  [ "$input_hash" = "$(hash_file "$input")" ] || die 'OTA source changed; no files written'
  install_loader "$1"
  update_components
  if [ "$PLATFORM" = hawi ]; then
    menu_mount
    "$BINDIR/hawi_ta" "$BY/uefisecapp$target" "$WORK/uefisecapp.img"
    write_block "$WORK/uefisecapp.img" "$BY/uefisecapp$target"
  else
    if [ -n "$ota_abl" ]; then write_block "$ota_abl" "$BY/abl$target"; fi
  fi
  if [ "${3:-0}:${4:-0}" != 0:0 ]; then patch_partitions "${3:-0}" "${4:-0}" "$target"; fi
  if [ "$PLATFORM" = canoe ]; then
    marker=$DEST/.ota-canoe-$target
    backup_file "$marker"
    result_hash=$(hash_file "$input")
    printf 'v2|%s|%s\n' "$input_hash" "$result_hash" >"$marker"
    trace "Canoe OTA record: source_sha256=$input_hash, target_sha256=$result_hash"
  fi
  sync
}
[ "$(id -u)" = 0 ] || die 'Root permission is required'
case "$BASE" in /data/user/[0-9]*/com.gbl.canoe.hawi/files/runtime | /data/data/com.gbl.canoe.hawi/files/runtime) ;; *) die 'Invalid application runtime directory' ;; esac
platform_check
if [ "${1:-}" = platform-check ]; then printf '%s\n' "$PLATFORM"; exit 0; fi
if [ "${1:-}" = inspect ]; then inspect; exit 0; fi
if [ "${1:-}" = session ]; then
  SESSION=1
  acquire
  printf 'READY\n'
  if IFS= read -r action && [ "$action" = COMMIT ]; then COMMITTED=1; fi
  exit 0
fi
[ "${1:-}" = patch-images ] || persist_check
acquire
command=$1
shift
case "$command" in
  archive-input) save_original "$2" "$1" ;;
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
  patch-loader) patch_loader "$@" ;;
  prepare-entry) prepare_entry ;;
  update-components) update_components ;;
  install-loader) install_loader "$1" ;;
  check-abl) check_abl "$1" ;;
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
  patch-partitions) patch_partitions "$@" ;;
  patch-images) patch_images "$@" ;;
  *) die 'Unknown operation' ;;
esac

COMMITTED=1
