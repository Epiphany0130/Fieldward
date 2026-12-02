import os
import tempfile
import threading
import unittest
import uuid

from diagnosis_recovery import DiagnosisRecovery
from metered_provider import MeteredProvider


class MeteredProviderTest(unittest.TestCase):
    def test_anonymous_interview_calls_persist_counts_and_failures_without_diagnosis_operations(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'interview-usage.sqlite')
            journal = DiagnosisRecovery(path)
            replies = [
                {'usage': {'prompt_tokens':4, 'completion_tokens':3, 'total_tokens':7, 'answer':'private'}},
                {'usage': {'prompt_tokens':1, 'completion_tokens':2, 'total_tokens':3}},
                TimeoutError('supplier timeout'),
            ]
            def post(*args):
                result = replies.pop(0)
                if isinstance(result, Exception):
                    raise result
                return result
            metered = MeteredProvider(post, journal, None)
            try:
                metered({'model':'mimo-v2.6-pro', 'messages':['private']}, 5, threading.Event())
                metered({'model':'mimo-v2.5-tts', 'messages':['private']}, 5, threading.Event())
                with self.assertRaises(TimeoutError):
                    metered({'model':'mimo-v2.5-tts'}, 5, threading.Event())
            finally:
                journal.close()
            reopened = DiagnosisRecovery(path)
            try:
                records = reopened.export_provider_usage()
                self.assertCountEqual([(r['model'],r['status'],r['total_tokens']) for r in records],
                    [('mimo-v2.6-pro','KNOWN',7),('mimo-v2.5-tts','KNOWN',3),('mimo-v2.5-tts','UNKNOWN',None)])
                self.assertEqual(set(records[0]), {'id','model','status','prompt_tokens','completion_tokens','total_tokens'})
                self.assertEqual(reopened.db.execute('SELECT count(*) FROM pending').fetchone(), (0,))
                self.assertEqual(reopened.db.execute('SELECT count(*) FROM staged').fetchone(), (0,))
                self.assertFalse(reopened.recoverable)
            finally:
                reopened.close()

    def test_failed_provider_gate_never_dispatches_or_records_call(self):
        with tempfile.TemporaryDirectory() as directory:
            store = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            operation = str(uuid.uuid4())
            store.remember(1, str(uuid.uuid4()), operation)
            sent = []
            def blocked(): raise RuntimeError('provider gate rejected')
            metered = MeteredProvider(lambda *args: sent.append(1), store, operation, before_call=blocked)
            with self.assertRaises(RuntimeError): metered({'model': 'mimo-v2.6-pro'}, 5, threading.Event())
            self.assertEqual(sent, [])
            self.assertEqual(store.export_provider_usage(), [])
            store.close()
    def test_close_waits_for_inflight_usage_to_be_recorded(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            operation = str(uuid.uuid4())
            store = DiagnosisRecovery(path)
            store.remember(1, str(uuid.uuid4()), operation)
            started, release = threading.Event(), threading.Event()
            def post(*args):
                started.set()
                release.wait(2)
                return {'usage': {'prompt_tokens': 1, 'completion_tokens': 2, 'total_tokens': 3}}
            errors = []
            def call():
                try: MeteredProvider(post, store, operation)({'model': 'mimo-v2.6-pro'}, 5, threading.Event())
                except Exception as exc: errors.append(exc)
            worker = threading.Thread(target=call)
            worker.start()
            self.assertTrue(started.wait(1))
            store.close()
            release.set()
            worker.join(2)
            self.assertEqual(errors, [])
            reopened = DiagnosisRecovery(path)
            self.assertEqual(reopened.db.execute('SELECT status,total_tokens FROM provider_usage').fetchone(), ('KNOWN', 3))
            reopened.close()

    def test_full_ledger_rejects_new_calls_without_deleting_unexported(self):
        with tempfile.TemporaryDirectory() as directory:
            store = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            store.MAX_PROVIDER_CALLS = 1
            operation = str(uuid.uuid4())
            store.remember(1, str(uuid.uuid4()), operation)
            calls = []
            def post(*args): calls.append(1); raise TimeoutError()
            metered = MeteredProvider(post, store, operation)
            for error in (TimeoutError, RuntimeError):
                with self.assertRaises(error): metered({'model': 'mimo-v2.6-pro'}, 5, threading.Event())
            self.assertEqual(calls, [1])
            self.assertEqual(store.db.execute('SELECT status FROM provider_usage').fetchall(), [('UNKNOWN',)])
            store.close()

    def test_export_acknowledgement_removes_only_known_records_without_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            store = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            operation = str(uuid.uuid4())
            store.remember(1, str(uuid.uuid4()), operation)
            def known(*args): return {'usage': {'prompt_tokens': 4, 'completion_tokens': 3, 'total_tokens': 7}}
            MeteredProvider(known, store, operation)({'model': 'mimo-v2.6-pro'}, 5, threading.Event())
            def unknown(*args): raise TimeoutError()
            with self.assertRaises(TimeoutError):
                MeteredProvider(unknown, store, operation)({'model': 'mimo-v2.6-pro'}, 5, threading.Event())
            columns = {r[1] for r in store.db.execute('PRAGMA table_info(provider_usage)')}
            self.assertFalse(columns & {'account', 'session', 'operation'})
            records = store.export_provider_usage()
            self.assertEqual(len(records), 2)
            known = next(item for item in records if item['status'] == 'KNOWN')
            unknown = next(item for item in records if item['status'] == 'UNKNOWN')
            with self.assertRaises(ValueError): store.ack_provider_usage([known, unknown])
            self.assertEqual(len(store.export_provider_usage()), 2)
            store.observe_provider_usage(unknown['id'], {'prompt_tokens': 1, 'completion_tokens': 2, 'total_tokens': 3})
            with self.assertRaises(ValueError): store.ack_provider_usage([unknown])
            changed = dict(known, total_tokens=999)
            with self.assertRaises(ValueError): store.ack_provider_usage([changed])
            store.ack_provider_usage([known])
            store.ack_provider_usage([known])
            self.assertEqual([r['id'] for r in store.export_provider_usage()], [unknown['id']])
            store.close()

    def test_existing_identity_schema_is_migrated_without_identity_columns(self):
        import sqlite3
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            call = str(uuid.uuid4())
            session_marker = str(uuid.uuid4())
            db = sqlite3.connect(path)
            db.execute("CREATE TABLE provider_usage (id TEXT PRIMARY KEY, operation TEXT NOT NULL, account INTEGER NOT NULL, session TEXT NOT NULL, model TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'UNKNOWN', prompt_tokens INTEGER, completion_tokens INTEGER, total_tokens INTEGER)")
            db.execute("INSERT INTO provider_usage VALUES (?,?,?,?,'mimo-v2.6-pro','KNOWN',1,2,3)", (call, str(uuid.uuid4()), 12345678, session_marker))
            db.commit(); db.close()
            store = DiagnosisRecovery(path)
            self.assertEqual(store.export_provider_usage()[0]['total_tokens'], 3)
            self.assertFalse({r[1] for r in store.db.execute('PRAGMA table_info(provider_usage)')} & {'account', 'session', 'operation'})
            store.close()
            with open(path, 'rb') as raw: self.assertNotIn(session_marker.encode(), raw.read())

    def test_failed_migration_closes_sqlite_and_releases_lock(self):
        import sqlite3
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            db = sqlite3.connect(path)
            db.execute('CREATE TABLE provider_usage (unexpected TEXT)')
            db.commit(); db.close()
            original_connect = sqlite3.connect
            opened = []
            def track(*args, **kwargs):
                conn = original_connect(*args, **kwargs)
                opened.append(conn)
                return conn
            with patch('diagnosis_recovery.sqlite3.connect', side_effect=track):
                with self.assertRaises(ValueError): DiagnosisRecovery(path)
            with self.assertRaises(sqlite3.ProgrammingError): opened[0].execute('SELECT 1')
            db = original_connect(path)
            db.execute('DROP TABLE provider_usage'); db.commit(); db.close()
            reopened = DiagnosisRecovery(path)
            reopened.close()
    def test_reported_usage_is_persisted_without_request_or_response_content(self):
        with tempfile.TemporaryDirectory() as directory:
            store = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            operation = str(uuid.uuid4())
            store.remember(1, str(uuid.uuid4()), operation)
            def post(body, timeout, cancelled):
                return {'usage': {'prompt_tokens': 4, 'completion_tokens': 3, 'total_tokens': 7}, 'text': 'private reply'}
            MeteredProvider(post, store, operation)({'model': 'mimo-v2.6-pro', 'audio': 'private audio'}, 5, threading.Event())
            row = store.db.execute('SELECT model,status,prompt_tokens,completion_tokens,total_tokens FROM provider_usage').fetchone()
            self.assertEqual(row, ('mimo-v2.6-pro', 'KNOWN', 4, 3, 7))
            with open(os.path.join(directory, 'outbox'), 'rb') as raw:
                self.assertNotIn(b'private', raw.read())
            store.close()

    def test_timeout_or_invalid_usage_stays_unknown_across_restart(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            operation = str(uuid.uuid4())
            store = DiagnosisRecovery(path)
            store.remember(1, str(uuid.uuid4()), operation)
            def timeout(*args): raise TimeoutError()
            with self.assertRaises(TimeoutError):
                MeteredProvider(timeout, store, operation)({'model': 'mimo-v2.6-pro'}, 5, threading.Event())
            store.close()
            store = DiagnosisRecovery(path)
            self.assertEqual(store.db.execute('SELECT status,total_tokens FROM provider_usage').fetchone(), ('UNKNOWN', None))
            store.close()

    def test_inconsistent_usage_remains_unknown_and_cancellation_does_not_send(self):
        with tempfile.TemporaryDirectory() as directory:
            store = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            operation = str(uuid.uuid4())
            store.remember(1, str(uuid.uuid4()), operation)
            def post(*args): return {'usage': {'prompt_tokens': 4, 'completion_tokens': 3, 'total_tokens': 100}}
            metered = MeteredProvider(post, store, operation)
            metered({'model': 'mimo-v2.6-pro'}, 5, threading.Event())
            cancelled = threading.Event()
            cancelled.set()
            with self.assertRaises(InterruptedError): metered({'model': 'mimo-v2.6-pro'}, 5, cancelled)
            self.assertEqual(store.db.execute('SELECT status,total_tokens FROM provider_usage').fetchall(), [('UNKNOWN', None)])
            store.close()
