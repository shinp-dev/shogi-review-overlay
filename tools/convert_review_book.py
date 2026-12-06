#!/usr/bin/env python3
"""Convert the evaluated YaneuraOu DB2016 text book into an offline indexed SQLite database."""
import argparse
import pathlib
import re
import sqlite3

MOVE = re.compile(r"(?:[1-9][a-i][1-9][a-i]\+?|[PLNSGBR]\*[1-9][a-i])\Z")

def convert(source, target):
    source, target = pathlib.Path(source), pathlib.Path(target)
    tmp = target.with_name(target.name + ".tmp")
    if target.exists() or tmp.exists():
        raise FileExistsError("Remove the old output explicitly before rebuilding")
    target.parent.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(tmp)
    try:
        db.execute("CREATE TABLE book(position TEXT NOT NULL, move TEXT NOT NULL, score INTEGER NOT NULL, depth INTEGER NOT NULL, PRIMARY KEY(position, move)) WITHOUT ROWID")
        sql = """INSERT INTO book VALUES(?,?,?,?)
                 ON CONFLICT(position,move) DO UPDATE SET score=excluded.score, depth=excluded.depth
                 WHERE excluded.depth > book.depth"""
        batch = []
        position = None
        with source.open(encoding="utf-8-sig") as src:
            if not src.readline().startswith("#YANEURAOU-DB2016"):
                raise ValueError("Not a YaneuraOu DB2016 text book")
            for n, line in enumerate(src, 2):
                parts = line.split()
                if not parts or parts[0].startswith("#"):
                    continue
                if parts[0] == "sfen":
                    if len(parts) != 5 or parts[2] not in ("b", "w"):
                        raise ValueError(f"Invalid SFEN at line {n}")
                    position = " ".join(parts[1:4])
                    continue
                if position is None or len(parts) != 5:
                    raise ValueError(f"Invalid move row at line {n}")
                if not MOVE.fullmatch(parts[0]):
                    continue
                score, depth = int(parts[2]), int(parts[3])
                # Do not map non-evaluation sentinel values into ordinary centipawns.
                if not -30000 <= score <= 30000 or depth < 0:
                    continue
                batch.append((position, parts[0], score, depth))
                if len(batch) >= 10000:
                    db.executemany(sql, batch)
                    batch.clear()
            db.executemany(sql, batch)
        db.execute("PRAGMA user_version=1")
        rows = db.execute("SELECT count(*) FROM book").fetchone()[0]
        if rows == 0:
            raise ValueError("No usable move records")
        db.commit()
        db.close()
        tmp.replace(target)
        print(f"{rows} move records: {target}")
    except BaseException:
        db.close()
        tmp.unlink(missing_ok=True)
        raise

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", help="Evaluated DB2016 text file (not a frequency-only book)")
    parser.add_argument("target", type=pathlib.Path)
    args = parser.parse_args()
    convert(args.source, args.target)
