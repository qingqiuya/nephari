#!/usr/bin/env python3
"""Supplemental HOST SQLite checks, not Android BackupManager end-to-end.

Executes schema and parameterized statements extracted from production Kotlin.
Reference policy itself is exercised by MessageReferenceMapTest (real Kotlin).
Only synthetic in-memory databases are used; no dependencies beyond stdlib.
"""
from pathlib import Path
import re
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = (ROOT / 'app/src/main/java/top/nephari/backup/BackupManager.kt').read_text()
SCHEMA = (ROOT / 'app/src/main/java/top/nephari/data/NephariDb.kt').read_text()


def statement(prefix):
    return next(s for s in re.findall(r'"([^"\n]+)"', SOURCE) if s.startswith(prefix))


def database():
    db = sqlite3.connect(':memory:')
    for table in ('messages', 'conversations', 'favorites', 'branch_active'):
        sql = re.search(r'CREATE TABLE (?:IF NOT EXISTS )?' + table + r'\([\s\S]*?\n\s*\)', SCHEMA)[0]
        db.execute(sql)
    db.execute('ALTER TABLE messages ADD COLUMN parent_id INTEGER NOT NULL DEFAULT 0')
    db.execute('ALTER TABLE messages ADD COLUMN branch INTEGER NOT NULL DEFAULT 0')
    return db


MSG = statement('INSERT INTO messages(conv_id,seq,role,content,cmd,tool_calls,tool_call_id,tool_name,status,created_at)')
FAV = statement('INSERT OR REPLACE INTO favorites(')
PARENT = statement('UPDATE messages SET parent_id=')
ACTIVE = statement('INSERT OR REPLACE INTO branch_active(')


def add_message(db, conv=1, seq=1, role='assistant'):
    return db.execute(MSG, (conv, seq, role, 'synthetic', None, None, None, None, None, 123)).lastrowid


class BackupFavoriteSqlTest(unittest.TestCase):
    def test_same_database_sequence_does_not_reset(self):
        db = database()
        db.execute("INSERT INTO messages(id,conv_id,seq,role,content,created_at) VALUES(900,1,1,'user','seed',0)")
        db.execute('DELETE FROM messages')
        first = add_message(db, role='user')
        second = add_message(db, seq=3)
        self.assertGreater(first, 900)
        # Source ids can have arbitrary gaps: 41 -> first, 88 -> second.
        db.execute(FAV, (1, second, 3, 'assistant', 'snapshot', 1))
        db.execute(PARENT, (first, 2, second, 1))
        db.execute(ACTIVE, (1, first, 2, 1))
        self.assertEqual((second,), db.execute('SELECT m.id FROM favorites f JOIN messages m ON m.id=f.msg_id AND m.conv_id=f.conv_id').fetchone())
        self.assertEqual((first, 2), db.execute('SELECT parent_id,branch FROM messages WHERE id=?', (second,)).fetchone())
        self.assertEqual((first,), db.execute('SELECT user_mid FROM branch_active').fetchone())

    def test_seq_is_not_unique_in_or_across_conversations(self):
        db = database()
        ids = [add_message(db, conv=c, seq=7) for c in (1, 1, 2)]
        self.assertEqual(3, len(set(ids)))
        for conv, msg in zip((1, 1, 2), ids):
            db.execute(FAV, (conv, msg, 7, 'assistant', 'snapshot', 1))
        self.assertEqual(3, db.execute('SELECT COUNT(*) FROM favorites f JOIN messages m ON m.id=f.msg_id AND m.conv_id=f.conv_id').fetchone()[0])

    def test_detached_snapshots_remain_distinct_and_cannot_bind_later(self):
        db = database()
        for index in range(3):
            db.execute(FAV, (1, -index - 1, 1, 'assistant', 'legacy snapshot', 1))
        for _ in range(10):
            add_message(db)
        self.assertEqual(3, db.execute('SELECT COUNT(*) FROM favorites').fetchone()[0])
        self.assertEqual(0, db.execute('SELECT COUNT(*) FROM favorites f JOIN messages m ON m.id=f.msg_id').fetchone()[0])
        self.assertEqual(1, db.execute('DELETE FROM favorites WHERE conv_id=1 AND msg_id=-2').rowcount)

    def test_chat_transaction_rolls_back_messages_and_favorites(self):
        db = database()
        old = add_message(db)
        db.execute(FAV, (1, old, 1, 'assistant', 'original', 1))
        db.commit()
        try:
            with db:
                db.execute('DELETE FROM messages')
                db.execute('DELETE FROM favorites')
                new = add_message(db)
                db.execute(FAV, (1, new, 1, 'assistant', 'new', 1))
                db.execute(FAV, (1, None, 1, 'assistant', 'invalid', 1))  # NOT NULL without a default
        except sqlite3.IntegrityError:
            pass
        self.assertEqual((old, 'original'), db.execute('SELECT msg_id,excerpt FROM favorites').fetchone())
        self.assertEqual((old,), db.execute('SELECT id FROM messages').fetchone())

    def test_merge_route_statically_excludes_chat_and_favorites(self):
        # Source guard, not a dynamic Android MERGE invocation.
        merge = SOURCE.split('// ★ 合并/追加：', 1)[1].split('// ③ 写 key', 1)[0]
        self.assertNotIn('replaceChatData', merge)
        self.assertNotIn('replaceFavorites', merge)
        self.assertNotIn('replaceConversations', merge)
        self.assertIn('mergeMemories', merge)


if __name__ == '__main__':
    unittest.main(verbosity=2)
