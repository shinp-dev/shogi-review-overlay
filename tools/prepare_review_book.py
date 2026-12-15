#!/usr/bin/env python3
"""Prepare the pinned upstream book as an APK asset; never runs on the phone."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import urllib.request

from convert_review_book import convert, verify

URL = "https://github.com/yaneurao/YaneuraOu/releases/download/new_petabook233/new_petabook_20250505c.7z"
SHA256 = "158a891fcb685af65a7d633541b5af57eb085422ff26372d53f6d92158031fb3"
ROOT = Path(__file__).resolve().parents[1]
CACHE = ROOT / ".book-cache"
NOTICE = """New Petabook 2.33 million positions (2025-05-05c)
Copyright (c) YaneuraOu team
Source: https://github.com/yaneurao/YaneuraOu/releases/tag/new_petabook233
The upstream release declares the following license: MIT License.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
"""

def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()

def sevenzip():
    for name in ("7z", "7zz", "7za"):
        path = shutil.which(name)
        if path:
            return path
    for env in ("ProgramFiles", "ProgramFiles(x86)"):
        p = Path(os.environ.get(env, "")) / "7-Zip" / "7z.exe"
        if p.is_file():
            return str(p)
    raise RuntimeError("Install 7-Zip (7z, 7zz or 7za) before building the APK")

def main(out):
    out = Path(out).resolve()
    CACHE.mkdir(parents=True, exist_ok=True)
    out.mkdir(parents=True, exist_ok=True)
    # An exact fixture from this converter/input pair avoids regenerating a
    # 348 MB intermediate. Ordinary builds still follow upstream unchanged.
    prebuilt = os.environ.get("SHOGI_LAB_BOOK_SQLITE")
    if prebuilt:
        db = Path(prebuilt)
        if digest(db) != "2e174dc1f0976adbcab9870fc23b4034a3ca4050e42668b01f6a4e97d8c60303":
            raise RuntimeError("Lab opening-book SHA-256 mismatch")
        verify(db)
        dst = out / "review-book-v2.sqlite"
        try:
            dst.unlink(missing_ok=True)
            os.link(db, dst)
        except OSError:
            shutil.copyfile(db, dst)
        (out / "review-book-license.txt").write_text(NOTICE, encoding="utf-8")
        return
    archive = CACHE / "new_petabook_20250505c.7z"
    if not archive.is_file() or digest(archive) != SHA256:
        part = archive.with_suffix(".part")
        try:
            with urllib.request.urlopen(URL, timeout=120) as src, part.open("wb") as dst:
                shutil.copyfileobj(src, dst, 1024 * 1024)
            if digest(part) != SHA256:
                raise RuntimeError("Upstream opening book SHA-256 mismatch")
            part.replace(archive)
        finally:
            part.unlink(missing_ok=True)
    with tempfile.TemporaryDirectory(dir=CACHE) as folder:
        temp = Path(folder)
        subprocess.run([sevenzip(), "x", "-y", "-o" + str(temp), str(archive)], check=True)
        sources = []
        for p in temp.rglob("*"):
            if p.is_file():
                with p.open("rb") as f:
                    if f.read(64).lstrip(b"\xef\xbb\xbf").startswith(b"#YANEURAOU-DB2016"):
                        sources.append(p)
        if len(sources) != 1:
            raise RuntimeError("Expected exactly one DB2016 book file")
        db = temp / "review-book-v2.sqlite"
        convert(sources[0], db)
        verify(db)
        # Keep the previous valid asset until the replacement is ready.
        shutil.copyfile(db, out / "review-book-v2.sqlite.tmp")
        (out / "review-book-v2.sqlite.tmp").replace(out / "review-book-v2.sqlite")
        notice = NOTICE
        for p in temp.rglob("*"):
            if p.is_file() and p.name.lower().startswith(("license", "licence", "copyright")):
                notice += "\n\nUpstream file " + p.name + ":\n" + p.read_text(encoding="utf-8", errors="replace")
        (out / "review-book-license.txt").write_text(notice, encoding="utf-8")
        print(f"Packaged opening book: {(out / 'review-book-v2.sqlite').stat().st_size} bytes")

if __name__ == "__main__":
    main(sys.argv[1])
