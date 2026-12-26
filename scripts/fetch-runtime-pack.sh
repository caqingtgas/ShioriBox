#!/usr/bin/env bash
set -euo pipefail

# v3: fetch-runtime-pack.sh [cache-dir] [pack-file] [both|arm64ec|wow64]
# Set SHIORI_WITH_GRAPHICS=1 to include optional renderers and Turnip.
# Uses GNU tar, zstd (reference encoder 1.5.5), curl, sha256sum and Python 3.
# Only the cleaned image is cached. The verified upstream image is temporary.
OUT_DIR="${1:-./out/runtime-pack}"
PACK_FILE="${2:-./out/shioribox-golden-runtime-v3.shioripack}"
STACKS="${3:-both}"
GRAPHICS="${SHIORI_WITH_GRAPHICS:-0}"
case "$STACKS" in both|arm64ec|wow64) ;; *) echo "Choose both, arm64ec or wow64" >&2; exit 2 ;; esac
case "$GRAPHICS" in 0|1) ;; *) echo "SHIORI_WITH_GRAPHICS must be 0 or 1" >&2; exit 2 ;; esac
mkdir -p "$OUT_DIR" "$(dirname "$PACK_FILE")"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
WORK="$(mktemp -d "$OUT_DIR/.pack-XXXXXXXX")"
PACK_TMP=""
trap 'rm -rf "$WORK"; if [[ -n "${PACK_TMP:-}" ]]; then rm -f "$PACK_TMP"; fi' EXIT
PACK_TMP="$(mktemp "$PACK_FILE.XXXXXXXX")"

# SHA-256 of the filtered tar stream is independent of the zstd encoder version.
CLEAN_TAR_SHA256=50abeca3957ba2a10767812065d39fd355561b7f97066885bd3ec92f16b34e63
CLEAN_IMAGEFS_SHA256=e8f4bcdbd357cfb4b75c4afbd9d43510ea23c945bf521f45149db7c9af832439

digest() {
    sha256sum < "$1" | cut -d' ' -f1
}

clean_imagefs() {
    local source="$1" target="$2" temp="$WORK/imagefs-clean.tar.zst"
    # Stream the verified tar through GNU tar. Never unpack upstream links or files on the host.
    zstd -dc "$source" | tar --delete --file=- usr/share/fonts/truetype/ms/ |
        zstd -q -16 --single-thread -c > "$temp"
    local tar_sha
    tar_sha="$(zstd -dc "$temp" | sha256sum | cut -d' ' -f1)"
    if [[ "$tar_sha" != "$CLEAN_TAR_SHA256" ]]; then
        echo "Filtered imagefs failed the clean tar digest check" >&2
        return 1
    fi
    tar --zstd -tf "$temp" > "$WORK/imagefs-files"
    if grep -Eiq '(^|/)usr/share/fonts/truetype/ms(/|$)' "$WORK/imagefs-files"; then
        echo "Microsoft font directory remains in filtered imagefs" >&2
        return 1
    fi
    if [[ "$(digest "$temp")" != "$CLEAN_IMAGEFS_SHA256" ]]; then
        echo "Unexpected zstd output. Use the reference encoder zstd 1.5.5 for the pinned v3 archive." >&2
        return 1
    fi
    mv -f "$temp" "$target"
}

fetch_component() {
    local id="$1" group="$2" name="$3" sha="$4" url
    shift 4
    case "$group" in
        arm64ec|wow64) [[ "$STACKS" == both || "$STACKS" == "$group" ]] || return 0 ;;
        graphics) [[ "$GRAPHICS" == 1 ]] || return 0 ;;
        base) ;;
        *) return 1 ;;
    esac
    local dest="$OUT_DIR/$name" source_sha="$sha" clean_name=imagefs-clean.tar.zst
    if [[ "$id" == bionic-imagefs && -f "$OUT_DIR/$clean_name" && "$(digest "$OUT_DIR/$clean_name")" == "$CLEAN_IMAGEFS_SHA256" ]]; then
        printf '%s\t%s\t%s\t%s\t%s\n' "$id" "$group" "$clean_name" "$CLEAN_IMAGEFS_SHA256" "$source_sha" >> "$WORK/components.tsv"
        return 0
    fi
    if [[ ! -f "$dest" || "$(digest "$dest")" != "$sha" ]]; then
        echo "[ShioriBox] Downloading $name"
        : > "$WORK/$name"
        for url in "$@"; do
            curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 "$url" -o "$WORK/download.part"
            cat "$WORK/download.part" >> "$WORK/$name"
        done
        if [[ "$(digest "$WORK/$name")" != "$sha" ]]; then
            echo "SHA-256 mismatch for $name" >&2
            return 1
        fi
        if [[ "$id" == bionic-imagefs ]]; then
            dest="$WORK/$name"
        else
            mv -f "$WORK/$name" "$dest"
        fi
    fi
    if [[ "$id" == bionic-imagefs ]]; then
        name="$clean_name"
        clean_imagefs "$dest" "$OUT_DIR/$name"
        sha="$CLEAN_IMAGEFS_SHA256"
    fi
    printf '%s\t%s\t%s\t%s\t%s\n' "$id" "$group" "$name" "$sha" "$source_sha" >> "$WORK/components.tsv"
}

# Commit/tag and release files pinned to RuntimeCatalog.defaultComponents().
fetch_component bionic-imagefs base imagefs.tar.zst 7838756e6a05c91afff68f4bf12aa2780f815877753f8dd354e203e99b9caf8a https://raw.githubusercontent.com/Other-backup/winlator-imagefs-v2/6a08be6ea2d142c7739707a1aa5bbe1fac2c4c75/imagefs.tar.zst.00 https://raw.githubusercontent.com/Other-backup/winlator-imagefs-v2/6a08be6ea2d142c7739707a1aa5bbe1fac2c4c75/imagefs.tar.zst.01
fetch_component proton-wine-11.0-7-arm64ec arm64ec proton-11.0-7-arm64ec.tar.zst 0f53fcbc0517a106b37c243eae68648c292932b5c540611ac02dcc0fff4673fb https://github.com/stevenmx2/winlator-imagefs-v2/releases/download/proton11-zstd22-58ce04c/proton-11.0-7-arm64ec.tar.zst
fetch_component fexcore-2605 arm64ec fexcore-2605.tzst 2de0a0502190bfc96e62f1f9a252dec9cd81b59c3fbda763dfc5bea812afd437 https://raw.githubusercontent.com/utkarshdalal/GameNative/2ff40e1829e9002b90af8fc2a211ec580a62446d/app/src/main/assets/fexcore/fexcore-2605.tzst
fetch_component proton-10.0-4-x86_64 wow64 proton-10.0-4-x86_64.wcp 36a21542e053cf035b5d87aeeef4fb27a207a850d49001ea29e74ea41da97a1b https://downloads.gamenative.app/proton-10.0-4-x86_64.wcp
fetch_component box64-0.4.4 wow64 box64-0.4.4.wcp 2114616740833aebe8cf36a8406a3086db973b2fd389a25102f6ff5c4281d653 https://downloads.gamenative.app/box64-0.4.4.wcp
fetch_component noto-sans-cjk base NotoSansCJK-Regular.ttc b76b0433203017ca80401b2ee0dd69350349871c4b19d504c34dbdd80541690a https://raw.githubusercontent.com/notofonts/noto-cjk/165c01b46ea533872e002e0785ff17e44f6d97d8/Sans/OTC/NotoSansCJK-Regular.ttc
fetch_component noto-serif-cjk base NotoSerifCJK-Regular.ttc 5d9c31a059600193c9d7968a998bde886ccdc77e934006ad243b41794c496a7d https://raw.githubusercontent.com/notofonts/noto-cjk/9b0f1436e455d902de067a2501422e5dc71ad16b/Serif/OTC/NotoSerifCJK-Regular.ttc
fetch_component biz-ud-gothic base BIZUDGothic-Regular.ttf 7d2b48d84ef4e65c9f85bcf65fb1fb41c92b134be641fab6a7141d597c9a92b0 https://raw.githubusercontent.com/googlefonts/morisawa-biz-ud-gothic/965d8bbf9bc04dbac008adce48ba801ec09c8ecb/fonts/ttf/BIZUDGothic-Regular.ttf
fetch_component biz-udp-gothic base BIZUDPGothic-Regular.ttf 258d7156c165f2ff774b6efee637c22c3b950de0d8a10e501137061bc8085d01 https://raw.githubusercontent.com/googlefonts/morisawa-biz-ud-gothic/965d8bbf9bc04dbac008adce48ba801ec09c8ecb/fonts/ttf/BIZUDPGothic-Regular.ttf
fetch_component biz-ud-mincho base BIZUDMincho-Regular.ttf 468ee6d9b149ca144809e03841bf18740ecf014e055a00da6ecaf1aaf4165af2 https://raw.githubusercontent.com/googlefonts/morisawa-biz-ud-mincho/6d243f7e38a37e8fe5c44edda192b380fb43c8f5/fonts/ttf/BIZUDMincho-Regular.ttf
fetch_component biz-udp-mincho base BIZUDPMincho-Regular.ttf dbcea04578ac1e9d3484525e870ce491bd04361768f4d2ba4b827d96e20f891d https://raw.githubusercontent.com/googlefonts/morisawa-biz-ud-mincho/6d243f7e38a37e8fe5c44edda192b380fb43c8f5/fonts/ttf/BIZUDPMincho-Regular.ttf
fetch_component lavfilters-0.79.2-x86 base LAVFilters-0.79.2-x86.zip 489fa876fd160f7ebaf7f0f3d776bac37e510ca8db1a051ce604eea08b2cebae https://github.com/Nevcairiel/LAVFilters/releases/download/0.79.2/LAVFilters-0.79.2-x86.zip
fetch_component vulkan-wrapper base wrapper-gamenative-20261212.tzst a6fb9e2948d4133cb603a9138ea2e422a6c462f834ef384a2a4fd2ab571e2557 https://downloads.gamenative.app/graphics_driver/wrapper-gamenative-20261212.tzst
fetch_component mesa-zink-gl base extra_libs.tzst e27859423f4f151ef48bb2f076043cda45fd46de1df5eea2ceed30bcf0ebd38a https://raw.githubusercontent.com/Stredohori/Winlator-CMOD/26f65e9f82cc314a4c1f2656f2c76786c59bf68f/app/src/main/assets/graphics_driver/extra_libs.tzst
fetch_component cnc-ddraw graphics cnc-ddraw.zip 0b13ab89a64c9918189b1dadd449ef6ed3cb3b7b19cabd96d8adbd95505bb908 https://github.com/FunkyFr3sh/cnc-ddraw/releases/download/v7.1.0.0/cnc-ddraw.zip
fetch_component dxvk-1.11.1-sarek graphics dxvk-1.11.1-sarek.tzst ce37f7d779e1f9ec51bc01997a7bedc31ad5e5c16f96c26840f9389f034fe3f2 https://raw.githubusercontent.com/utkarshdalal/GameNative/387824d30400261484c32c4266729e0d40fc32fd/app/src/main/assets/dxwrapper/dxvk-1.11.1-sarek.tzst
fetch_component dxvk-2.4.1 graphics dxvk-2.4.1.tar.gz 7b23db4e1386b5d9a3ec0d83daa8b06096b758639185c11a673373a5ae478d54 https://github.com/doitsujin/dxvk/releases/download/v2.4.1/dxvk-2.4.1.tar.gz
fetch_component turnip graphics adrenotools-turnip26.0.0_R8.tzst a79e67a397f94e8e809676c7753580db77b390b7f7631368256af33d0654cd11 https://downloads.gamenative.app/graphics_driver/adrenotools-turnip26.0.0_R8.tzst

# Hash the actual bytes written to the ZIP. Only the explicit list above can enter the bundle.
python3 - "$OUT_DIR" "$WORK" "$PACK_TMP" <<'PY'
import hashlib, json, pathlib, sys, zipfile

out, work, pack_tmp = map(pathlib.Path, sys.argv[1:])
entries, stacks = [], {}
with zipfile.ZipFile(pack_tmp, "w", compression=zipfile.ZIP_STORED) as archive:
    for line in (work / "components.tsv").read_text().splitlines():
        cid, group, filename, expected, source = line.split("\t")
        if group in ("arm64ec", "wow64"):
            stacks.setdefault(group, []).append(cid)
        h = hashlib.sha256()
        size = 0
        with (out / filename).open("rb") as infile, archive.open(filename, "w") as dest:
            for data in iter(lambda: infile.read(1024 * 1024), b""):
                dest.write(data)
                h.update(data)
                size += len(data)
        if h.hexdigest() != expected:
            raise SystemExit("Digest mismatch during packaging: " + filename)
        entry = dict(id=cid, fileName=filename, sizeBytes=size, sha256=expected)
        if expected != source:
            entry["sourceSha256"] = source
        entries.append(entry)
    manifest = dict(schemaVersion=1, packName="shioribox-golden-runtime-v3", engineStacks=stacks, entries=entries)
    payload = json.dumps(manifest, indent=2).encode("utf-8")
    # Use the same stable ZIP timestamp as the component entries.
    with archive.open("shioripack.json", "w") as dest:
        dest.write(payload)
    (work / "shioripack.json").write_bytes(payload)
print("[ShioriBox] Verified manifest entries:", len(entries))
PY
mv -f "$WORK/shioripack.json" "$OUT_DIR/shioripack.json"
mv -f "$PACK_TMP" "$PACK_FILE"
echo "[ShioriBox] Offline runtime pack ready: $PACK_FILE"
