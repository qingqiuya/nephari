#!/usr/bin/env bash
# Resource-only generation with ImageMagick 7; no build/install/test actions.
# Usage: bash tools/generate-launcher-icon.sh user-image.png output-res-directory
set -euo pipefail
source_image=${1:?source PNG required}
res=${2:?output resource directory required}
# Extract the supplied cloud/N/star, excluding the baked rounded tile and black corners.
# A small edge fade blends the original dark backdrop into the solid adaptive background.
art=( "$source_image" -crop 1100x850+77+190 +repage
  '(' -size 1100x850 xc:black -fill white -draw 'rectangle 55,55 1044,794' -blur 0x25 ')'
  -alpha off -compose CopyOpacity -composite -compose Over )
for entry in mdpi:48:108 hdpi:72:162 xhdpi:96:216 xxhdpi:144:324 xxxhdpi:192:432; do
  IFS=: read -r density legacy adaptive <<< "$entry"
  mkdir -p "$res/mipmap-$density"
  # The artwork occupies 64/108 of the adaptive canvas, inside its central safe area.
  width=$((adaptive * 64 / 108))
  magick "${art[@]}" -resize "${width}x" -gravity center -background none \
    -extent "${adaptive}x${adaptive}" "$res/mipmap-$density/ic_launcher_foreground.png"
  width=$((legacy * 88 / 100))
  magick "${art[@]}" -resize "${width}x" -gravity center -background '#131A3A' \
    -extent "${legacy}x${legacy}" -alpha remove -alpha off "$res/mipmap-$density/ic_launcher.png"
  magick "$res/mipmap-$density/ic_launcher.png" \
    '(' -size "${legacy}x${legacy}" xc:none -fill white \
      -draw "circle $((legacy/2)),$((legacy/2)) $((legacy/2)),0" ')' \
    -alpha off -compose CopyOpacity -composite "$res/mipmap-$density/ic_launcher_round.png"
done
