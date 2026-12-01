"""Local-test-only crash recovery for operation identities and concise reports.

Only the report fields required for completion are staged; media and full
transcripts are never stored. Confirmed completion or authoritative terminal
rejection removes the staged report; transient failures retain it for retry.
"""
import fcntl
import json
import os
import sqlite3
import stat
import threading
import uuid
from urllib.error import HTTPError


class DiagnosisRecovery:
    def __init__(self, path):
        directory = os.path.dirname(os.path.abspath(path))
        info = os.stat(directory, follow_symlinks=False)
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
            raise ValueError('recovery directory must be private')
        self.lock = threading.RLock()
        lock_fd = os.open(path + '.lock', os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        self.owner = os.fdopen(lock_fd, 'a+b')
        try:
            os.fchmod(self.owner.fileno(), 0o600)
            fcntl.flock(self.owner, fcntl.LOCK_EX | fcntl.LOCK_NB)
            fd = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
            try:
                os.fchmod(fd, 0o600)
            finally:
                os.close(fd)
            self.db = sqlite3.connect(path, check_same_thread=False)
            self.db.execute('PRAGMA secure_delete=ON')
            self.db.execute('CREATE TABLE IF NOT EXISTS pending (operation TEXT PRIMARY KEY, account INTEGER NOT NULL, session TEXT NOT NULL)')
            self.db.execute('CREATE TABLE IF NOT EXISTS staged (operation TEXT PRIMARY KEY, request TEXT NOT NULL, event TEXT NOT NULL, epoch INTEGER NOT NULL, report TEXT NOT NULL)')
            self.db.commit()
            self.recoverable = {row[0] for row in self.db.execute('SELECT operation FROM pending')}
        except BaseException:
            self.owner.close()
            raise

    def remember(self, account, session, operation):
        if type(account) is not int or account <= 0:
            raise ValueError('invalid account')
        session, operation = str(uuid.UUID(session)), str(uuid.UUID(operation))
        with self.lock, self.db:
            if self.recoverable:
                raise RuntimeError('startup recovery pending')
            self.db.execute('INSERT INTO pending VALUES (?, ?, ?)', (operation, account, session))

    def forget(self, operation):
        with self.lock, self.db:
            operation = str(uuid.UUID(operation))
            self.db.execute('DELETE FROM staged WHERE operation = ?', (operation,))
            self.db.execute('DELETE FROM pending WHERE operation = ?', (operation,))
            self.recoverable.discard(operation)

    def stage_report(self, operation, request, event, epoch, report):
        operation = str(uuid.UUID(operation))
        def text(value, maximum):
            return isinstance(value, str) and len(value.encode('utf-16-le', errors='surrogatepass')) // 2 <= maximum
        if (not all(isinstance(v, str) and v.strip() and len(v) <= 150 for v in (request, event))
                or type(epoch) is not int or epoch < 0 or not isinstance(report, dict)
                or set(report) != {'directionId', 'summary', 'findings', 'presentationAdvice'}
                or not text(report['directionId'], 200) or not report['directionId'].strip()
                or not text(report['summary'], 2000)
                or (report['presentationAdvice'] is not None and not text(report['presentationAdvice'], 500))
                or not isinstance(report['findings'], list) or len(report['findings']) > 100
                or any(not isinstance(f, dict) or set(f) != {'capabilityId', 'outcome', 'highlight'}
                       or not text(f['capabilityId'], 200) or not f['capabilityId'].strip()
                       or f['outcome'] not in ('PASSED', 'NEEDS_PRACTICE', 'PENDING')
                       or not text(f['highlight'], 500) for f in report['findings'])):
            raise ValueError('invalid staged report')
        encoded = json.dumps(report, ensure_ascii=False, separators=(',', ':'))
        if len(encoded.encode('utf-8')) > 262144:
            raise ValueError('staged report too large')
        with self.lock, self.db:
            if not self.db.execute('SELECT 1 FROM pending WHERE operation=?', (operation,)).fetchone():
                raise ValueError('unknown operation')
            existing = self.db.execute('SELECT request,event,epoch,report FROM staged WHERE operation=?', (operation,)).fetchone()
            values = (request, event, epoch, encoded)
            if existing is not None and existing != values:
                raise ValueError('staged report conflict')
            self.db.execute('INSERT OR IGNORE INTO staged VALUES (?,?,?,?,?)', (operation, *values))

    def defer_staged(self, operation):
        operation = str(uuid.UUID(operation))
        with self.lock:
            if not self.db.execute('SELECT 1 FROM staged WHERE operation=?', (operation,)).fetchone():
                raise ValueError('no staged report')
            self.recoverable.add(operation)

    def retry_pending(self, api):
        with self.lock:
            rows = [row for row in self.db.execute('SELECT p.account,p.session,p.operation,s.request,s.event,s.epoch,s.report FROM pending p LEFT JOIN staged s ON s.operation=p.operation')
                    if row[2] in self.recoverable]
        for account, session, operation, request, event, epoch, report in rows:
            try:
                if report is not None:
                    result = api.recover_diagnosis(account, session, operation, request, event, json.loads(report), epoch)
                    if isinstance(result, dict) and result.get('sessionId') == session:
                        self.forget(operation)
                    continue
                result = api.cancel_diagnosis_operation(account, session, operation)
                if isinstance(result, dict) and ((result.get('cancelled') is True) != (result.get('completed') is True)):
                    self.forget(operation)
            except HTTPError as error:
                if report is not None and error.code == 410:
                    self.forget(operation)
                error.close()
                continue
            except Exception:
                continue
        with self.lock:
            return not self.recoverable

    def close(self):
        with self.lock:
            self.db.close()
            self.owner.close()
