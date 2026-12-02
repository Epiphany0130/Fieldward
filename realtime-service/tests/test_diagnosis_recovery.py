import os
import sqlite3
import tempfile
import time
import unittest
import uuid

from diagnosis_recovery import DiagnosisRecovery


class Api:
    def __init__(self):
        self.calls = []
        self.fail = False
    def cancel_diagnosis_operation(self, account, session, operation):
        self.calls.append((account, session, operation))
        if self.fail:
            raise OSError('unavailable')
        return {'cancelled': True}


class RecoveryTest(unittest.TestCase):
    def test_expired_report_is_scrubbed_before_retry_without_losing_cancellation_identity(self):
        class Offline(Api):
            def recover_diagnosis(self, *args):
                raise AssertionError('expired report must never be transmitted')
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            store = DiagnosisRecovery(path)
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            store.remember(3, session, operation)
            report = {'directionId': 'java', 'summary': 'temporary_private_highlight',
                      'findings': [], 'presentationAdvice': None}
            store.stage_report(operation, 'finish', 'event', 1, report)
            expires = store.db.execute('SELECT expires_at FROM staged').fetchone()[0]
            self.assertAlmostEqual(expires - time.time(), 86400, delta=3)
            with store.db:
                store.db.execute('UPDATE staged SET expires_at=1')
            store.close()
            store = DiagnosisRecovery(path)
            self.assertEqual(store.db.execute('SELECT count(*) FROM staged').fetchone()[0], 0)
            api = Offline()
            api.fail = True
            self.assertFalse(store.retry_pending(api))
            self.assertEqual(api.calls, [(3,session,operation)])
            api.fail = False
            self.assertTrue(store.retry_pending(api))
            store.close()
            with open(path, 'rb') as database:
                self.assertNotIn(b'temporary_private_highlight', database.read())

    def test_legacy_report_without_age_is_scrubbed_but_operation_is_reconciled(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            operation, session = str(uuid.uuid4()), str(uuid.uuid4())
            with sqlite3.connect(path) as legacy:
                legacy.execute('CREATE TABLE pending (operation TEXT PRIMARY KEY, account INTEGER, session TEXT)')
                legacy.execute('CREATE TABLE staged (operation TEXT PRIMARY KEY, request TEXT, event TEXT, epoch INTEGER, report TEXT)')
                legacy.execute('INSERT INTO pending VALUES (?,3,?)', (operation, session))
                legacy.execute("INSERT INTO staged VALUES (?,'req','event',0,'legacy_transient_text')", (operation,))
            legacy.close()
            recovery = DiagnosisRecovery(path)
            api = Api()
            self.assertTrue(recovery.retry_pending(api))
            self.assertEqual(api.calls, [(3, session, operation)])
            recovery.close()
            with open(path, 'rb') as database:
                self.assertNotIn(b'legacy_transient_text', database.read())

    def test_live_retry_purges_expired_payload_and_duplicate_stage_keeps_deadline(self):
        with tempfile.TemporaryDirectory() as directory:
            recovery = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            operation, session = str(uuid.uuid4()), str(uuid.uuid4())
            recovery.remember(3, session, operation)
            report = {'directionId': 'java', 'summary': 'brief', 'findings': [], 'presentationAdvice': None}
            recovery.stage_report(operation, 'finish', 'event', 1, report)
            with recovery.db:
                recovery.db.execute('UPDATE staged SET expires_at=1')
            recovery.stage_report(operation, 'finish', 'event', 1, report)
            self.assertEqual(recovery.db.execute('SELECT expires_at FROM staged').fetchone()[0], 1)
            recovery.defer_staged(operation)
            api = Api()
            self.assertTrue(recovery.retry_pending(api))
            self.assertEqual(api.calls, [(3, session, operation)])
            self.assertEqual(recovery.db.execute('SELECT count(*) FROM staged').fetchone()[0], 0)
            recovery.close()

    def test_staged_report_rejects_nested_raw_data_in_field_values(self):
        with tempfile.TemporaryDirectory() as directory:
            store = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            operation = str(uuid.uuid4())
            store.remember(3, str(uuid.uuid4()), operation)
            base = {'directionId': 'java', 'summary': 'brief', 'findings': [], 'presentationAdvice': None}
            for invalid in (
                {**base, 'summary': {'transcript': 'private'}},
                {**base, 'directionId': {'media': 'private'}},
                {**base, 'presentationAdvice': ['private']},
                {**base, 'findings': [{'capabilityId': 'java', 'outcome': 'PASSED', 'highlight': {'transcript': 'private'}}]},
            ):
                with self.assertRaises(ValueError):
                    store.stage_report(operation, 'finish', 'event', 1, invalid)
            self.assertEqual(store.db.execute('SELECT count(*) FROM staged').fetchone()[0], 0)
            store.close()
    def test_terminal_report_recovery_discards_outbox_but_transient_error_preserves_it(self):
        from urllib.error import HTTPError
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            store = DiagnosisRecovery(path)
            store.remember(3, session, operation)
            store.stage_report(operation, 'finish', 'event', 1, {'directionId':'java','summary':'brief','findings':[],'presentationAdvice':None})
            store.close()
            store = DiagnosisRecovery(path)
            class Error(Api):
                def __init__(self, code): super().__init__(); self.code = code
                def recover_diagnosis(self, *args): raise HTTPError('http://127.0.0.1', self.code, 'failure', {}, None)
            self.assertFalse(store.retry_pending(Error(503)))
            self.assertEqual(store.db.execute('SELECT count(*) FROM staged').fetchone()[0], 1)
            self.assertTrue(store.retry_pending(Error(410)))
            self.assertEqual(store.db.execute('SELECT count(*) FROM staged').fetchone()[0], 0)
            self.assertEqual(store.db.execute('SELECT count(*) FROM pending').fetchone()[0], 0)
            store.close()
    def test_staged_report_rejects_raw_extra_fields_and_conflicting_retry(self):
        with tempfile.TemporaryDirectory() as directory:
            store = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            store.remember(3, session, operation)
            report = {'directionId': 'java', 'summary': 'brief', 'findings': [], 'presentationAdvice': None}
            with self.assertRaises(ValueError):
                store.stage_report(operation, 'finish', 'event', 1, {**report, 'transcript': 'private'})
            store.stage_report(operation, 'finish', 'event', 1, report)
            store.stage_report(operation, 'finish', 'event', 1, report)
            with self.assertRaises(ValueError):
                store.stage_report(operation, 'other', 'event', 1, report)
            store.forget(operation)
            self.assertEqual(store.db.execute('SELECT count(*) FROM staged').fetchone()[0], 0)
            store.close()
    def test_failed_report_recovery_keeps_outbox_and_blocks_new_operations(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            store = DiagnosisRecovery(path)
            store.remember(3, session, operation)
            store.stage_report(operation, 'finish', 'event', 1, {'directionId': 'java', 'summary': 'brief', 'findings': [], 'presentationAdvice': None})
            store.close()
            store = DiagnosisRecovery(path)
            class Offline(Api):
                def recover_diagnosis(self, *args): raise OSError('offline')
            api = Offline()
            self.assertFalse(store.retry_pending(api))
            self.assertEqual(api.calls, [])
            with self.assertRaises(RuntimeError): store.remember(3, str(uuid.uuid4()), str(uuid.uuid4()))
            self.assertEqual(store.db.execute('SELECT count(*) FROM staged').fetchone()[0], 1)
            store.close()
    def test_staged_report_is_retried_after_restart_without_cancelling(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            report = {'directionId': 'java', 'summary': 'brief', 'findings': [], 'presentationAdvice': None}
            store = DiagnosisRecovery(path)
            store.remember(3, session, operation)
            store.stage_report(operation, 'finish', 'event', 1, report)
            store.close()
            class Recover(Api):
                def recover_diagnosis(self, *args):
                    self.calls.append(args)
                    return {'sessionId': session}
            store = DiagnosisRecovery(path)
            api = Recover()
            self.assertTrue(store.retry_pending(api))
            self.assertEqual(api.calls, [(3, session, operation, 'finish', 'event', report, 1)])
            store.close()
    def test_staged_report_survives_abrupt_exit(self):
        import subprocess
        import sys
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            script = ("import os,sys; from diagnosis_recovery import DiagnosisRecovery; "
                      "s=DiagnosisRecovery(sys.argv[1]); s.remember(3,sys.argv[2],sys.argv[3]); "
                      "s.stage_report(sys.argv[3],'finish','event',1,{'directionId':'java','summary':'brief','findings':[],'presentationAdvice':None}); os._exit(0)")
            subprocess.run([sys.executable, '-c', script, path, session, operation], check=True)
            store = DiagnosisRecovery(path)
            class Recover(Api):
                def recover_diagnosis(self, *args):
                    self.calls.append(args)
                    return {'sessionId': session}
            api = Recover()
            self.assertTrue(store.retry_pending(api))
            self.assertEqual(api.calls[0][2], operation)
            store.close()
    def test_restart_retries_only_metadata_and_preserves_failures(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            store = DiagnosisRecovery(path)
            store.remember(3, session, operation)
            store.close()
            store = DiagnosisRecovery(path)
            api = Api()
            api.fail = True
            self.assertFalse(store.retry_pending(api))
            api.fail = False
            self.assertTrue(store.retry_pending(api))
            self.assertEqual(api.calls, [(3, session, operation)] * 2)
            self.assertTrue(store.retry_pending(api))
            store.close()
            with open(path, 'rb') as f:
                self.assertNotIn(b'private transcript', f.read())
    def test_recovery_after_abrupt_process_exit(self):
        import subprocess
        import sys
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            script = ("import os, sys; from diagnosis_recovery import DiagnosisRecovery; "
                      "store = DiagnosisRecovery(sys.argv[1]); "
                      "store.remember(3, sys.argv[2], sys.argv[3]); os._exit(0)")
            subprocess.run([sys.executable, '-c', script, path, session, operation], check=True)
            store = DiagnosisRecovery(path)
            api = Api()
            self.assertTrue(store.retry_pending(api))
            self.assertEqual(api.calls, [(3, session, operation)])
            store.close()

    def test_recovery_does_not_cancel_operations_created_by_live_process(self):
        with tempfile.TemporaryDirectory() as directory:
            store = DiagnosisRecovery(os.path.join(directory, 'recovery.sqlite'))
            store.remember(3, str(uuid.uuid4()), str(uuid.uuid4()))
            api = Api()
            self.assertTrue(store.retry_pending(api))
            self.assertEqual(api.calls, [])
            store.close()

    def test_unresolved_startup_recovery_blocks_new_work(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            store = DiagnosisRecovery(path)
            store.remember(3, str(uuid.uuid4()), str(uuid.uuid4()))
            store.close()
            store = DiagnosisRecovery(path)
            with self.assertRaises(RuntimeError):
                store.remember(3, str(uuid.uuid4()), str(uuid.uuid4()))
            self.assertTrue(store.retry_pending(Api()))
            store.remember(3, str(uuid.uuid4()), str(uuid.uuid4()))
            store.close()

    def test_rejects_shared_storage_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            os.chmod(directory, 0o755)
            with self.assertRaises(ValueError):
                DiagnosisRecovery(os.path.join(directory, 'recovery.sqlite'))

    def test_journal_is_private_during_transaction(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            store = DiagnosisRecovery(path)
            store.db.execute('BEGIN IMMEDIATE')
            store.db.execute('INSERT INTO pending VALUES (?, ?, ?)', (str(uuid.uuid4()), 3, str(uuid.uuid4())))
            self.assertTrue(os.path.exists(path + '-journal'))
            self.assertEqual(os.stat(path + '-journal').st_mode & 0o077, 0)
            store.db.rollback()
            store.close()

    def test_storage_files_are_private(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            store = DiagnosisRecovery(path)
            store.remember(3, str(uuid.uuid4()), str(uuid.uuid4()))
            for name in os.listdir(directory):
                self.assertEqual(os.stat(os.path.join(directory, name)).st_mode & 0o077, 0)
            store.close()

    def test_recovery_network_call_does_not_hold_store_lock(self):
        import threading
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            store = DiagnosisRecovery(path)
            operation = str(uuid.uuid4())
            store.remember(3, str(uuid.uuid4()), operation)
            store.close()
            store = DiagnosisRecovery(path)
            entered, release = threading.Event(), threading.Event()
            class Slow(Api):
                def cancel_diagnosis_operation(self, *args):
                    entered.set()
                    release.wait(3)
                    return {'cancelled': True}
            thread = threading.Thread(target=store.retry_pending, args=(Slow(),))
            thread.start()
            self.assertTrue(entered.wait(1))
            acquired = store.lock.acquire(timeout=.2)
            try:
                self.assertTrue(acquired)
            finally:
                if acquired: store.lock.release()
                release.set()
                thread.join()
                store.close()

    def test_conflicting_terminal_response_stays_pending(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            store = DiagnosisRecovery(path)
            store.remember(3, str(uuid.uuid4()), str(uuid.uuid4()))
            store.close()
            store = DiagnosisRecovery(path)
            class Conflicting(Api):
                def cancel_diagnosis_operation(self, *args):
                    return {'cancelled': True, 'completed': True}
            self.assertFalse(store.retry_pending(Conflicting()))
            store.close()

    def test_already_completed_is_terminal_but_not_cancellation(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            store = DiagnosisRecovery(path)
            store.remember(3, str(uuid.uuid4()), str(uuid.uuid4()))
            store.close()
            store = DiagnosisRecovery(path)
            class Completed(Api):
                def cancel_diagnosis_operation(self, *args):
                    return {'cancelled': False, 'completed': True}
            self.assertTrue(store.retry_pending(Completed()))
            store.close()

    def test_exclusive_owner(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'recovery.sqlite')
            first = DiagnosisRecovery(path)
            with self.assertRaises(BlockingIOError):
                DiagnosisRecovery(path)
            first.close()
            second = DiagnosisRecovery(path)
            second.close()

class LifecycleRecoveryTest(unittest.TestCase):
    def test_media_close_failure_after_staging_leaves_report_recoverable(self):
        from diagnosis_session import DiagnosisSession
        from fake_provider import FakeProvider
        from test_diagnosis_session import Api as SessionApi, Planner, grant
        class ApiWithOperation(SessionApi):
            def register_diagnosis_operation(self, *args): return {'epoch': 0}
        class BrokenMedia(FakeProvider):
            def close(self, session_id): raise OSError('close failed')
        with tempfile.TemporaryDirectory() as directory:
            recovery = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            secret, session = b'x' * 32, str(uuid.uuid4())
            service = DiagnosisSession(secret, ApiWithOperation(), BrokenMedia(), Planner(), lambda *args: None, recovery=recovery)
            service.begin(3, session, grant(secret, 3, session), 'PHONE')
            with self.assertRaises(OSError): service.complete('finish', 'event')
            self.assertIn(service.operation, recovery.recoverable)
            self.assertEqual(recovery.db.execute('SELECT count(*) FROM staged').fetchone()[0], 1)
            recovery.close()
    def test_disconnect_during_atomic_request_preserves_staged_result(self):
        import threading
        from diagnosis_session import DiagnosisSession
        from fake_provider import FakeProvider
        from test_diagnosis_session import Api as SessionApi, Planner, grant
        class Slow(SessionApi):
            def __init__(self): super().__init__(); self.entered, self.release = threading.Event(), threading.Event()
            def register_diagnosis_operation(self, *args): return {'epoch': 0}
            def complete_diagnosis(self, *args): self.entered.set(); self.release.wait(3); raise OSError('offline')
            def cancel_diagnosis_operation(self, *args): self.calls.append('cancel_operation'); return {'cancelled': True}
        with tempfile.TemporaryDirectory() as directory:
            recovery = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            api, secret, session = Slow(), b'x' * 32, str(uuid.uuid4())
            service = DiagnosisSession(secret, api, FakeProvider(), Planner(), lambda *args: None, recovery=recovery)
            service.begin(3, session, grant(secret, 3, session), 'PHONE')
            def complete():
                try: service.complete('finish', 'event')
                except Exception: pass
            worker = threading.Thread(target=complete); worker.start()
            self.assertTrue(api.entered.wait(1))
            service.disconnect()
            api.release.set(); worker.join(3)
            self.assertFalse(worker.is_alive())
            self.assertNotIn('cancel_operation', api.calls)
            self.assertEqual(recovery.db.execute('SELECT count(*) FROM staged').fetchone()[0], 1)
            recovery.close()
    def test_disconnect_after_report_staged_does_not_cancel_recoverable_completion(self):
        from diagnosis_session import DiagnosisSession
        from fake_provider import FakeProvider
        from test_diagnosis_session import Api as SessionApi, Planner, grant
        class Offline(SessionApi):
            def register_diagnosis_operation(self, *args): return {'epoch': 0}
            def complete_diagnosis(self, *args): raise OSError('offline')
            def cancel_diagnosis_operation(self, *args):
                self.calls.append('cancel_operation')
                return {'cancelled': True, 'completed': False}
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            recovery = DiagnosisRecovery(path)
            api, secret, session = Offline(), b'x' * 32, str(uuid.uuid4())
            service = DiagnosisSession(secret, api, FakeProvider(), Planner(), lambda *args: None, recovery=recovery)
            service.begin(3, session, grant(secret, 3, session), 'PHONE')
            with self.assertRaises(OSError): service.complete('finish', 'event')
            service.disconnect()
            self.assertNotIn('cancel_operation', api.calls)
            self.assertEqual(recovery.db.execute('SELECT count(*) FROM staged').fetchone()[0], 1)
            recovery.close()
            recovery = DiagnosisRecovery(path)
            class Retry(Api):
                def recover_diagnosis(self, *args): self.calls.append(args); return {'sessionId': session}
            retry = Retry()
            self.assertTrue(recovery.retry_pending(retry))
            self.assertEqual(retry.calls[0][3:5], ('finish', 'event'))
            recovery.close()
    def test_abrupt_exit_during_completion_recovers_generated_report_without_raw_media(self):
        import subprocess
        import sys
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            script = '''
import os,sys,uuid
from diagnosis_recovery import DiagnosisRecovery
from diagnosis_session import DiagnosisSession
from fake_provider import FakeProvider
from test_diagnosis_session import Api, Planner, grant
class Crashing(Api):
    def register_diagnosis_operation(self,*args): return {'epoch':0}
    def complete_diagnosis(self,*args): os._exit(73)
class InputPlanner(Planner):
    def observe(self, points): self.transient = points
s=DiagnosisRecovery(sys.argv[1]); secret=b'x'*32; session=str(uuid.uuid4())
d=DiagnosisSession(secret,Crashing(),FakeProvider(),InputPlanner(),lambda *a:None,recovery=s)
d.begin(3,session,grant(secret,3,session),'PHONE')
d.media(b'UNIQUE_MEDIA_4c6a72'); d.media_provider.cache(session,b'UNIQUE_MEDIA_4c6a72','UNIQUE_TRANSCRIPT_08eb92')
d.observe(['UNIQUE_TRANSCRIPT_08eb92']); d.complete('finish','event')
'''
            child = subprocess.run([sys.executable, '-c', script, path], env={**os.environ, 'PYTHONPATH': '.:tests'})
            self.assertEqual(child.returncode, 73)
            with open(path, 'rb') as stored:
                before = stored.read()
            self.assertIn(b'Practice', before)  # The concise staged report exists.
            self.assertNotIn(b'UNIQUE_MEDIA_4c6a72', before)
            self.assertNotIn(b'UNIQUE_TRANSCRIPT_08eb92', before)
            class Recover(Api):
                def recover_diagnosis(self, *args):
                    self.calls.append(args)
                    return {'sessionId': args[1]}
            recovery, api = DiagnosisRecovery(path), Recover()
            self.assertTrue(recovery.retry_pending(api))
            self.assertEqual(api.calls[0][3:5], ('finish', 'event'))
            self.assertEqual(api.calls[0][5]['summary'], 'Practice')
            with open(path, 'rb') as stored:
                data = stored.read()
            self.assertNotIn(b'private', data)
            self.assertNotIn(b'Practice', data)
            recovery.close()
    def test_report_is_staged_before_network_completion(self):
        from diagnosis_session import DiagnosisSession
        from fake_provider import FakeProvider
        from test_diagnosis_session import Api as SessionApi, Planner, grant
        class Unavailable(SessionApi):
            def register_diagnosis_operation(self, *args): return {'epoch': 0}
            def complete_diagnosis(self, *args): raise OSError('offline')
        with tempfile.TemporaryDirectory() as directory:
            recovery = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            secret, session = b'x' * 32, str(uuid.uuid4())
            service = DiagnosisSession(secret, Unavailable(), FakeProvider(), Planner(), lambda *args: None, recovery=recovery)
            service.begin(3, session, grant(secret, 3, session), 'PHONE')
            with self.assertRaises(OSError): service.complete('finish', 'event')
            self.assertEqual(recovery.db.execute('SELECT count(*) FROM staged').fetchone()[0], 1)
            service.close()
            recovery.close()
    def test_disconnect_before_late_registration_leaves_tombstone(self):
        import threading
        from diagnosis_session import DiagnosisSession
        from fake_provider import FakeProvider
        from test_diagnosis_session import Planner, grant
        class RacingApi(Api):
            def __init__(self):
                super().__init__()
                self.entered, self.release = threading.Event(), threading.Event()
                self.cancelled = set()
            def register_diagnosis_operation(self, account, session, token, operation):
                self.entered.set()
                self.release.wait(3)
                if operation in self.cancelled:
                    raise ValueError('tombstoned')
                return {'epoch': 0}
            def cancel_diagnosis_operation(self, account, session, operation):
                self.cancelled.add(operation)
                return {'cancelled': True}
        with tempfile.TemporaryDirectory() as directory:
            recovery = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            api, secret, session = RacingApi(), b'x' * 32, str(uuid.uuid4())
            service = DiagnosisSession(secret, api, FakeProvider(), Planner(), lambda *args: None, recovery=recovery)
            errors = []
            def begin():
                try: service.begin(3, session, grant(secret, 3, session), 'PHONE')
                except Exception as error: errors.append(error)
            thread = threading.Thread(target=begin)
            thread.start()
            self.assertTrue(api.entered.wait(1))
            service.disconnect()
            api.release.set()
            thread.join(3)
            self.assertFalse(thread.is_alive())
            self.assertTrue(errors)
            self.assertEqual(service.state, 'closed')
            self.assertEqual(len(api.cancelled), 1)
            recovery.close()

    def test_completed_outcome_closes_without_claiming_cancellation(self):
        from diagnosis_session import DiagnosisSession
        from fake_provider import FakeProvider
        from test_diagnosis_session import Api as SessionApi, Planner, grant
        class Completed(SessionApi):
            def register_diagnosis_operation(self, *args): return {'epoch': 0}
            def cancel_diagnosis_operation(self, *args): return {'cancelled': False, 'completed': True}
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            recovery = DiagnosisRecovery(path)
            secret, session = b'x' * 32, str(uuid.uuid4())
            service = DiagnosisSession(secret, Completed(), FakeProvider(), Planner(), lambda *args: None, recovery=recovery)
            service.begin(3, session, grant(secret, 3, session), 'PHONE')
            self.assertFalse(service.disconnect())
            self.assertTrue(service.is_settled())
            recovery.close()
            recovery = DiagnosisRecovery(path)
            self.assertTrue(recovery.retry_pending(Api()))
            recovery.close()

    def test_unknown_registration_response_cancels_by_operation(self):
        from diagnosis_session import DiagnosisSession
        from fake_provider import FakeProvider
        from test_diagnosis_session import Planner, grant
        class LostRegistration(Api):
            def register_diagnosis_operation(self, account, session, token, operation):
                self.registered = (account, session, operation)
                raise OSError('response lost')
        with tempfile.TemporaryDirectory() as directory:
            recovery = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            api = LostRegistration()
            api.fail = True
            session, secret = str(uuid.uuid4()), b'x' * 32
            service = DiagnosisSession(secret, api, FakeProvider(), Planner(), lambda *args: None, recovery=recovery)
            with self.assertRaises(OSError):
                service.begin(3, session, grant(secret, 3, session), 'PHONE')
            self.assertEqual(service.state, 'pending_cancel')
            self.assertEqual(api.calls[0], api.registered)
            recovery.close()
            recovery = DiagnosisRecovery(os.path.join(directory, 'outbox'))
            api.fail = False
            self.assertTrue(recovery.retry_pending(api))
            self.assertEqual(api.calls[-1], api.registered)
            recovery.close()
