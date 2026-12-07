#!/usr/bin/env python3
"""Pack all usable DB2016 moves into one indexed SQLite row per position."""
import argparse
from contextlib import closing
import pathlib
import re
import sqlite3
import struct

MOVE = re.compile(r"(?:[1-9][a-i][1-9][a-i]\+?|[PLNSGBR]\*[1-9][a-i])\Z")
DROPS = "PLNSGBR"
RECORD = struct.Struct(">HhI")  # move bits, signed score, unsigned depth
VERSION = 2
EXPECTED_MOVES = 16070692
INITIAL = "lnsgkgsnl/1r5b1/ppppppppp/9/9/9/PPPPPPPPP/1B5R1/LNSGKGSNL b -"


def square(s):
    return (int(s[0]) - 1) * 9 + ord(s[1]) - ord("a")


def square_text(n):
    return f"{n // 9 + 1}{chr(ord('a') + n % 9)}"


def move_code(move):
    origin = 81 + DROPS.index(move[0]) if move[1] == "*" else square(move)
    return origin << 8 | square(move[2:]) << 1 | int(move.endswith("+"))


def move_text(code):
    origin, target = code >> 8, (code >> 1) & 127
    prefix = square_text(origin) if origin < 81 else DROPS[origin - 81] + "*"
    return prefix + square_text(target) + ("+" if code & 1 else "")


def pack(moves):
    ordered = sorted(moves.items(), key=lambda row: (-row[1][0], -row[1][1], move_text(row[0])))
    return b"".join(RECORD.pack(code, score, depth) for code, (score, depth) in ordered)


def merge(first, second):
    moves = {code: (score, depth) for code, score, depth in RECORD.iter_unpack(first)}
    for code, score, depth in RECORD.iter_unpack(second):
        if code not in moves or depth > moves[code][1]:
            moves[code] = (score, depth)
    return pack(moves)


def verify(target):
    with closing(sqlite3.connect(target)) as db:
        if db.execute("PRAGMA quick_check").fetchone()[0] != "ok":
            raise ValueError("Opening-book integrity check failed")
        if db.execute("PRAGMA user_version").fetchone()[0] != VERSION:
            raise ValueError("Wrong opening-book format")
        size, positions, invalid = db.execute(
            "SELECT sum(length(moves)), count(*), sum(length(moves)=0 OR length(moves)%8!=0) FROM book"
        ).fetchone()
        if not positions or invalid or size != EXPECTED_MOVES * RECORD.size:
            raise ValueError(f"Unexpected opening-book record count: {size}, {positions}, {invalid}")
        row = db.execute("SELECT moves FROM book WHERE position=?", (INITIAL,)).fetchone()
        if not row:
            raise ValueError("Opening book does not contain the initial position")
        print(f"{positions} positions, {size // RECORD.size} move records")


def convert(source, target):
    source, target = pathlib.Path(source), pathlib.Path(target)
    tmp = target.with_name(target.name + ".tmp")
    if target.exists() or tmp.exists():
        raise FileExistsError("Remove the old output explicitly before rebuilding")
    target.parent.mkdir(parents=True, exist_ok=True)
    try:
        with closing(sqlite3.connect(tmp)) as db:
            db.create_function("merge_moves", 2, merge)
            db.execute("CREATE TABLE book(position TEXT PRIMARY KEY NOT NULL, moves BLOB NOT NULL) WITHOUT ROWID")
            sql = """INSERT INTO book VALUES(?,?)
                     ON CONFLICT(position) DO UPDATE SET moves=merge_moves(book.moves, excluded.moves)"""
            batch, moves, position = [], {}, None

            def save_position():
                if moves:
                    batch.append((position, pack(moves)))
                    moves.clear()
                    if len(batch) >= 5000:
                        db.executemany(sql, batch)
                        batch.clear()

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
                        save_position()
                        position = " ".join(parts[1:4])
                        continue
                    if position is None or len(parts) != 5:
                        raise ValueError(f"Invalid move row at line {n}")
                    if not MOVE.fullmatch(parts[0]):
                        continue
                    score, depth = int(parts[2]), int(parts[3])
                    if not -30000 <= score <= 30000 or depth < 0:
                        continue
                    code = move_code(parts[0])
                    if code not in moves or depth > moves[code][1]:
                        moves[code] = (score, depth)
                save_position()
            db.executemany(sql, batch)
            if not db.execute("SELECT 1 FROM book LIMIT 1").fetchone():
                raise ValueError("No usable move records")
            db.execute(f"PRAGMA user_version={VERSION}")
            db.commit()
        tmp.replace(target)
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise


if __name__ == "__main__":
    import sys
    if len(sys.argv) == 3 and sys.argv[1] == "--verify":
        verify(pathlib.Path(sys.argv[2]))
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("source")
        parser.add_argument("target")
        args = parser.parse_args()
        convert(args.source, args.target)
