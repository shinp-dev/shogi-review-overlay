from contextlib import closing
import sqlite3
import tempfile
import unittest
from pathlib import Path
from convert_review_book import convert, INITIAL, MOVE, move_text, RECORD


class CompactBookTest(unittest.TestCase):
    def test_same_moves_scores_depth_and_order_as_old_schema(self):
        moves = [
            (INITIAL, "7g7f", 10, 4),
            (INITIAL, "2g2f", 20, 8),
            (INITIAL, "6g6f", 20, 8),
            (INITIAL, "4g4f", 20, 9),
            (INITIAL, "R*5e", -30000, 0),
            (INITIAL, "2b3c+", 20, 9),
            (INITIAL, "none", 0, 1),
            (INITIAL, "1g1f", 32000, 5),
            (INITIAL, "3g3f", 0, -1),
            ("9/9/9/9/9/9/9/9/9 w -", "P*4b", 8, 7),
            (INITIAL, "7g7f", 25, 7),
            (INITIAL, "7g7f", 99, 7),
            (INITIAL, "2g2f", 101, 2),
        ]
        with tempfile.TemporaryDirectory() as temp:
            source, target = Path(temp) / "input.txt", Path(temp) / "book.sqlite"
            with source.open("w", encoding="utf-8") as file:
                print("#YANEURAOU-DB2016", file=file)
                for index, (pos, move, score, depth) in enumerate(moves):
                    print(f"sfen {pos} {index + 1}\n{move} none {score} {depth} 1", file=file)
            convert(source, target)
            with closing(sqlite3.connect(target)) as db:
                compact = db.execute("SELECT position,moves FROM book ORDER BY position").fetchall()
            with closing(sqlite3.connect(":memory:")) as db:
                db.execute("CREATE TABLE old(position,move,score,depth,PRIMARY KEY(position,move))")
                db.executemany(
                    """INSERT INTO old VALUES(?,?,?,?) ON CONFLICT(position,move) DO UPDATE
                    SET score=excluded.score,depth=excluded.depth WHERE excluded.depth > old.depth""",
                    [m for m in moves if MOVE.fullmatch(m[1]) and abs(m[2]) <= 30000 and m[3] >= 0],
                )
                legacy = db.execute("SELECT * FROM old ORDER BY position,score DESC,depth DESC,move").fetchall()
            actual = [
                (pos, move_text(code), score, depth)
                for pos, payload in compact
                for code, score, depth in RECORD.iter_unpack(payload)
            ]
            self.assertEqual(2, len(compact))
            self.assertEqual(legacy, actual)


if __name__ == "__main__":
    unittest.main()
