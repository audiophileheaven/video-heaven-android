#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Download the core's sources (sources.tsv), check them, unpack them into native/src/<name>.
# What already lies in dl/ is not downloaded, only checked: the source archive that goes with each release brings all of it. Anything
# missing is downloaded only when you say so:  AHV_FETCH=1 native/fetch.sh   (or a file native/APPROVED beside this script).
# A file whose sum is not in SHA256SUMS yet is downloaded, its sum is written to SHA256SUMS.new, and the script stops: the
# sums are compared with the ones their makers publish, then moved into SHA256SUMS by hand. Later runs only accept those.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
may() { [[ -s APPROVED || -n "${AHV_FETCH:-}" ]] || { echo "$1 is not in native/dl: AHV_FETCH=1 native/fetch.sh downloads it from $2"; exit 1; }; }
# a folder's content as one sum: every file's name, whether it can be run, and what is in it
tree() { (cd "$1" && find . -name .git -prune -o \( -type f -o -type l \) -print | LC_ALL=C sort | while IFS= read -r f; do if [[ -L "$f" ]]; then echo "link $(readlink "$f") $f"; else echo "$([[ -x "$f" ]] && echo x || echo -) $(sha256sum < "$f" | cut -d' ' -f1) $f"; fi; done) | sha256sum | cut -d' ' -f1; }
mkdir -p dl src; : > SHA256SUMS.new; touch SHA256SUMS
new=0
while IFS=$'\t' read -r name version use url; do
  [[ -z "$name" || "$name" == \#* ]] && continue
  [[ "$use" == on || " ${WITH:-} " == *" $name "* ]] || continue
  if [[ "$url" == git+* ]]; then
    # a git tag with its submodules: the commits they stand for are what gets pinned
    repo=${url#git+}; tag=${repo#*#}; repo=${repo%%#*}
    if [[ -d "dl/$name-$version" && ! -d "dl/$name-$version/.git" ]]; then
      # (from the source archive, without its history: known by its content)
      file="$name-$version.tree"; sum=$(tree "dl/$name-$version")
    else
    [[ -d "dl/$name-$version/.git" ]] || { may "$name $version" "$repo"; }
    [[ -d "dl/$name-$version/.git" ]] || git clone -q --depth 1 --recursive --shallow-submodules --branch "$tag" "$repo" "dl/$name-$version"
    sum=$( (git -C "dl/$name-$version" rev-parse HEAD; git -C "dl/$name-$version" submodule status --recursive | awk '{print $1, $2}') | sha256sum | cut -d' ' -f1)
    file="$name-$version.git"
    fi
  else
    file="$name-$version.tar.${url##*.tar.}"
    [[ -f "dl/$file" ]] || { may "$file" "$url"; curl -fL --proto '=https' --retry 3 -sS -o "dl/$file.part" "$url"; mv "dl/$file.part" "dl/$file"; }
    sum=$(sha256sum "dl/$file" | cut -d' ' -f1)
  fi
  want=$(awk -v f="$file" '$2 == f {print $1}' SHA256SUMS)
  if [[ -z "$want" ]]; then
    echo "$sum  $file" >> SHA256SUMS.new; new=1; echo "new:  $file $sum"; continue
  fi
  [[ "$sum" == "$want" ]] || { echo "WRONG SUM: $file is $sum, wanted $want"; exit 1; }
  # each version has its own folder; src/<name> points at the one in use
  # (our changes to it are part of what it is: another patch, another unpacking; the old folder is set aside, not deleted)
  mine=$( { cat patches/"$name"-*.patch 2>/dev/null || true; } | sha256sum | cut -c1-12)
  if [[ "$(cat "src/$name-$version/.unpacked" 2>/dev/null)" != "$mine" ]] && ls patches/"$name"-*.patch >/dev/null 2>&1 && [[ -d "src/$name-$version" ]]; then
    mkdir -p work/old-src; mv "src/$name-$version" "work/old-src/$name-$version.$(date +%m%d-%H%M%S)"
  fi
  if [[ ! -f "src/$name-$version/.unpacked" ]]; then
    t=$(mktemp -d "src/unpack.XXXXXX")
    if [[ "$url" == git+* ]]; then cp -a "dl/$name-$version/." "$t/"; else tar -xf "dl/$file" -C "$t" --strip-components=1; fi
    for p in patches/"$name"-*.patch; do [[ -f "$p" ]] && patch -s -d "$t" -p1 < "$p"; done
    echo "$mine" > "$t/.unpacked"; mv -T "$t" "src/$name-$version"
  fi
  ln -sfn "$name-$version" "src/$name"
  echo "ok:   $file"
done < sources.tsv
[[ $new == 0 ]] || { echo; echo "Compare SHA256SUMS.new with the makers' own sums, then: cat SHA256SUMS.new >> SHA256SUMS"; exit 2; }
