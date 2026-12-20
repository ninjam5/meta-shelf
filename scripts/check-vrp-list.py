r"""Checks a real VRP game list against QuestShelf's own catalog rules.

    python scripts/check-vrp-list.py "C:\\path\\to\\VRP-GameList.txt"
    python scripts/check-vrp-list.py --from-rookie        (reads C:\\RSL\\meta.7z)

Why: the VRP list is a flat text file whose columns are named by its own header line, and
QuestShelf refuses catalog entries that break a rule (a package name that is not a real
package name, a title that is blank, two games whose download folder names collide). Whether
the real list survives those rules is the question that decides how much work a VRP catalog
source is, so it is answered by counting, not by guessing.

The rules below are copies of the ones in data/Catalog.kt (PackageNames.isValid, the safeId
character rule) and are kept as small plain expressions so they can be read side by side with
that file. If Catalog.kt changes, change this too - a stale copy here only misleads.

Nothing here touches the network, and nothing is written except stdout.
"""

import argparse
import collections
import os
import re
import subprocess
import sys
import tempfile

PACKAGE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$")
UNSAFE_ID = re.compile(r"[^A-Za-z0-9._-]")
COLUMNS = ["game name", "release name", "package name", "version code",
           "last updated", "size (mb)", "downloads", "rating", "rating count"]


def archive_passwords(rookie_dir):
    """The passwords to try, from vrp-public.json next to meta.7z: the decoded form first
    (that is what Rookie passes to 7z) and the raw base64 form second. Never printed."""
    import base64
    import json
    config = os.path.join(rookie_dir, "vrp-public.json")
    raw = ""
    try:
        raw = json.load(open(config, encoding="utf-8-sig")).get("password", "")
    except (OSError, ValueError):
        pass
    out = []
    if raw:
        out.append(raw)
        try:
            decoded = base64.b64decode(raw).decode("utf-8")
            out.insert(0, decoded)
        except (ValueError, UnicodeDecodeError):
            pass
    return out or [""]


def unpack_list(seven_zip, meta, keep_dir, passwords):
    """Extracts VRP-GameList.txt out of meta.7z into keep_dir and returns its path."""
    target = os.path.join(keep_dir, "VRP-GameList.txt")
    if os.path.exists(target):
        return target
    for password in passwords:
        done = subprocess.run(
            [seven_zip, "e", meta, "VRP-GameList.txt", "-o" + keep_dir, "-p" + password, "-y"],
            capture_output=True, text=True)
        if done.returncode == 0 and os.path.exists(target):
            return target
    sys.exit("could not unpack %s (is 7z at %s, and is vrp-public.json next to meta.7z?)" % (meta, seven_zip))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("list", nargs="?", help="path to VRP-GameList.txt")
    ap.add_argument("--from-rookie", action="store_true", help="read the list out of a Rookie install")
    ap.add_argument("--rookie-dir", default=r"C:\RSL", help="Rookie folder (default C:\\RSL)")
    args = ap.parse_args()

    path = args.list
    if not path:
        meta = os.path.join(args.rookie_dir, "meta.7z")
        seven = os.path.join(args.rookie_dir, "7z.exe")
        if not args.from_rookie or not os.path.exists(meta):
            sys.exit("give a list file, or install Rookie so %s exists" % meta)
        path = unpack_list(seven, meta, os.path.join(tempfile.gettempdir(), "questshelf-vrp"),
                           archive_passwords(args.rookie_dir))
    rows_text = open(path, encoding="utf-8-sig").read().splitlines()

    header = [c.strip().lower() for c in rows_text[0].split(";")]
    rows = [line.split(";") for line in rows_text[1:] if line.strip()]

    def column(name, fallback):
        return header.index(name) if name in header else fallback

    c_game, c_release = column("game name", 0), column("release name", 1)
    c_pkg, c_version = column("package name", 2), column("version code", 3)
    c_updated, c_size = column("last updated", 4), column("size (mb)", 5)

    print("file:            %s" % path)
    print("header:          %s" % " | ".join(header))
    print("data rows:       %d" % len(rows))
    print("columns per row: %s" % dict(collections.Counter(len(r) for r in rows)))
    if header[:len(COLUMNS)] != COLUMNS:
        print("NOTE: columns differ from the ones this script expects; results use the header names.")

    bad_pkg, bad_version, blank_title = [], [], 0
    folders = collections.Counter()
    ids = set()
    duplicate_ids = 0
    date_shapes = collections.Counter()
    sizes = []
    for r in rows:
        def cell(i):
            return r[i].strip() if len(r) > i else ""
        game, release, pkg = cell(c_game), cell(c_release), cell(c_pkg)
        if not PACKAGE.match(pkg):
            bad_pkg.append(pkg)
        if not re.match(r"^\d+$", cell(c_version)):
            bad_version.append(cell(c_version))
        if not game:
            blank_title += 1
        folders[(UNSAFE_ID.sub("_", game).lstrip(".") or "game").lower()] += 1
        rid = UNSAFE_ID.sub("_", release).lstrip(".")
        if rid in ids:
            duplicate_ids += 1
        ids.add(rid)
        date_shapes[re.sub(r"\d", "9", cell(c_updated))[:22]] += 1
        sizes.append(cell(c_size))

    packages = collections.Counter(r[c_pkg].strip() for r in rows if len(r) > c_pkg)
    numbers = [int(s) for s in sizes if re.match(r"^\d+$", s)]

    print("\n-- against QuestShelf's rules (data/Catalog.kt) --")
    print("package names refused by PackageNames.isValid : %d %s" % (len(bad_pkg), bad_pkg[:6]))
    print("version codes that are not a plain number     : %d %s" % (len(bad_version), bad_version[:6]))
    print("rows with a blank title                       : %d" % blank_title)
    dropped = sum(v - 1 for v in folders.values() if v > 1)
    print("rows dropped by the shared download-folder rule: %d (of %d folder names)" % (dropped, len(folders)))
    print("rows dropped by a duplicate id                 : %d" % duplicate_ids)

    print("\n-- shape of the data --")
    print("distinct packages            : %d" % len(packages))
    print("packages with >1 release     : %d (max %d releases on one package)"
          % (sum(1 for v in packages.values() if v > 1), max(packages.values())))
    print("'last updated' shapes        : %s" % date_shapes.most_common(3))
    print("size column numeric          : %d of %d, max %s MB, zero-size rows %d"
          % (len(numbers), len(sizes), max(numbers) if numbers else 0, sum(1 for n in numbers if n == 0)))
    print("releases tagged -OpenSource  : %d" % sum(1 for r in rows if "-OpenSource" in (r[c_release] if len(r) > c_release else "")))
    print("\nA row is only useful in QuestShelf if its files can be downloaded: this script")
    print("says nothing about the 7z payload or the mirror key - see docs/research/vrp-catalog.md.")


if __name__ == "__main__":
    main()
