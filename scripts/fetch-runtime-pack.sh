#!/usr/bin/env bash
set -euo pipefail

# ShioriBox（栞匣）离线黄金底座包下载与打包脚本（v2）
# 仅从公开开源仓库拉取可自由分发的运行组件并强制核对固定 SHA-256（不含任何微软专有文件或版权游戏资产）。

OUT_DIR="${1:-./out/runtime-pack}"
PACK_FILE="${2:-./out/shioribox-golden-runtime-v2.shioripack}"
mkdir -p "$OUT_DIR" "$(dirname "$PACK_FILE")"

# Resolve absolute output path BEFORE changing working directory
OUT_DIR_ABS="$(cd "$OUT_DIR" && pwd)"
PACK_DIR_ABS="$(cd "$(dirname "$PACK_FILE")" && pwd)"
PACK_ABS="$PACK_DIR_ABS/$(basename "$PACK_FILE")"
PACK_TMP="${PACK_ABS}.tmp.$$"

# Pinned official SHA-256 digests matching RuntimeCatalog.kt
SHA_IMAGEFS="7838756e6a05c91afff68f4bf12aa2780f815877753f8dd354e203e99b9caf8a"
SHA_PROTON="36a21542e053cf035b5d87aeeef4fb27a207a850d49001ea29e74ea41da97a1b"
SHA_BOX64="2114616740833aebe8cf36a8406a3086db973b2fd389a25102f6ff5c4281d653"
SHA_NOTO="b76b0433203017ca80401b2ee0dd69350349871c4b19d504c34dbdd80541690a"
SHA_LAV="489fa876fd160f7ebaf7f0f3d776bac37e510ca8db1a051ce604eea08b2cebae"
SHA_WRAPPER="2005169d30ab7558b0c404ff8a3d781cddfde2f012531e097ccc95c423a706a5"
SHA_ZINK_GL="e27859423f4f151ef48bb2f076043cda45fd46de1df5eea2ceed30bcf0ebd38a"

verify_sha256() {
  local file="$1"
  local expected="$2"
  local actual
  actual="$(sha256sum "$file" | awk '{print $1}')"
  if [ "$actual" != "$expected" ]; then
    echo "[ShioriBox] ERROR: SHA-256 mismatch for $file" >&2
    echo "  expected: $expected" >&2
    echo "  actual:   $actual" >&2
    return 1
  fi
}

download_verified() {
  local name="$1"
  local url="$2"
  local expected_sha="$3"
  local dest="$OUT_DIR_ABS/$name"
  if [ -f "$dest" ] && verify_sha256 "$dest" "$expected_sha" 2>/dev/null; then
    echo "[ShioriBox] Reusing verified $name"
    return 0
  fi
  rm -f "$dest" "$dest.part"
  echo "[ShioriBox] Downloading $name ..."
  curl -fL --retry 3 "$url" -o "$dest.part"
  verify_sha256 "$dest.part" "$expected_sha"
  mv -f "$dest.part" "$dest"
}

# 1. Bionic imagefs (split parts reassembled + full digest verified)
if [ ! -f "$OUT_DIR_ABS/imagefs.tar.zst" ] || ! verify_sha256 "$OUT_DIR_ABS/imagefs.tar.zst" "$SHA_IMAGEFS" 2>/dev/null; then
  rm -f "$OUT_DIR_ABS/imagefs.tar.zst" "$OUT_DIR_ABS/imagefs.tar.zst.00" "$OUT_DIR_ABS/imagefs.tar.zst.01" "$OUT_DIR_ABS/imagefs.tar.zst.part"
  echo "[ShioriBox] Downloading imagefs.tar.zst split parts ..."
  curl -fL --retry 3 "https://raw.githubusercontent.com/Other-backup/winlator-imagefs-v2/main/imagefs.tar.zst.00" -o "$OUT_DIR_ABS/imagefs.tar.zst.00"
  curl -fL --retry 3 "https://raw.githubusercontent.com/Other-backup/winlator-imagefs-v2/main/imagefs.tar.zst.01" -o "$OUT_DIR_ABS/imagefs.tar.zst.01"
  cat "$OUT_DIR_ABS/imagefs.tar.zst.00" "$OUT_DIR_ABS/imagefs.tar.zst.01" > "$OUT_DIR_ABS/imagefs.tar.zst.part"
  rm -f "$OUT_DIR_ABS/imagefs.tar.zst.00" "$OUT_DIR_ABS/imagefs.tar.zst.01"
  verify_sha256 "$OUT_DIR_ABS/imagefs.tar.zst.part" "$SHA_IMAGEFS"
  mv -f "$OUT_DIR_ABS/imagefs.tar.zst.part" "$OUT_DIR_ABS/imagefs.tar.zst"
else
  echo "[ShioriBox] Reusing verified imagefs.tar.zst"
fi

# 2. Proton 10.0-4 x86_64 WoW64 (includes prefixPack.txz + Wine builtin DLLs)
download_verified "proton-10.0-4-x86_64.wcp" "https://downloads.gamenative.app/proton-10.0-4-x86_64.wcp" "$SHA_PROTON"

# 3. Box64 0.4.4 Bionic
download_verified "box64-0.4.4.wcp" "https://downloads.gamenative.app/box64-0.4.4.wcp" "$SHA_BOX64"

# 4. Noto Sans CJK OTC (SIL OFL 1.1, SC/TC/JP/KR full glyphs)
download_verified "NotoSansCJK-Regular.ttc" "https://github.com/notofonts/noto-cjk/raw/main/Sans/OTC/NotoSansCJK-Regular.ttc" "$SHA_NOTO"

# 5. LAV Filters 0.79.2 x86 (GPL-2.0, FFmpeg-based DirectShow OP video decoder)
download_verified "LAVFilters-0.79.2-x86.zip" "https://github.com/Nevcairiel/LAVFilters/releases/download/0.79.2/LAVFilters-0.79.2-x86.zip" "$SHA_LAV"

# 6. Adreno Vulkan Wrapper + Mesa Zink OpenGL libraries (MIT, pinned Winlator-CMOD commit 26f65e9)
download_verified "wrapper.tzst" "https://raw.githubusercontent.com/Stredohori/Winlator-CMOD/26f65e9f82cc314a4c1f2656f2c76786c59bf68f/app/src/main/assets/graphics_driver/wrapper.tzst" "$SHA_WRAPPER"
download_verified "extra_libs.tzst" "https://raw.githubusercontent.com/Stredohori/Winlator-CMOD/26f65e9f82cc314a4c1f2656f2c76786c59bf68f/app/src/main/assets/graphics_driver/extra_libs.tzst" "$SHA_ZINK_GL"

# 7 & 8. Verify pinned SHA-256 checksums, write shioripack.json, and atomically build uncompressed ZIP (.shioripack)
trap 'rm -f "$PACK_TMP"' EXIT
python3 - "$OUT_DIR_ABS" "$PACK_TMP" "$SHA_IMAGEFS" "$SHA_PROTON" "$SHA_BOX64" "$SHA_NOTO" "$SHA_LAV" "$SHA_WRAPPER" "$SHA_ZINK_GL" <<'PY'
import hashlib, json, pathlib, sys, zipfile
out = pathlib.Path(sys.argv[1])
pack_tmp = pathlib.Path(sys.argv[2])
pinned = [
    ("bionic-imagefs", "imagefs.tar.zst", sys.argv[3]),
    ("proton-10.0-4-x86_64", "proton-10.0-4-x86_64.wcp", sys.argv[4]),
    ("box64-0.4.4", "box64-0.4.4.wcp", sys.argv[5]),
    ("noto-sans-cjk", "NotoSansCJK-Regular.ttc", sys.argv[6]),
    ("lavfilters-0.79.2-x86", "LAVFilters-0.79.2-x86.zip", sys.argv[7]),
    ("vulkan-wrapper", "wrapper.tzst", sys.argv[8]),
    ("mesa-zink-gl", "extra_libs.tzst", sys.argv[9]),
]
entries = []
for cid, fname, expected in pinned:
    p = out / fname
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    digest = h.hexdigest()
    assert digest == expected, f"Digest mismatch for {fname}: {digest} != {expected}"
    entries.append({
        "id": cid,
        "fileName": fname,
        "sizeBytes": p.stat().st_size,
        "sha256": digest,
    })
manifest = {"schemaVersion": 1, "packName": "shioribox-golden-runtime-v2", "entries": entries}
manifest_path = out / "shioripack.json"
manifest_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
print("[ShioriBox] Verified manifest entries:", len(entries))

with zipfile.ZipFile(pack_tmp, "w", compression=zipfile.ZIP_STORED) as zf:
    zf.write(manifest_path, arcname="shioripack.json")
    for _, fname, _ in pinned:
        zf.write(out / fname, arcname=fname)
PY
mv -f "$PACK_TMP" "$PACK_ABS"
trap - EXIT
ls -lh "$PACK_ABS"
echo "[ShioriBox] Offline runtime pack ready: $PACK_ABS"
