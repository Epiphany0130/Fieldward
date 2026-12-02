"""Local-test-only crash recovery for operation identities and concise reports.

Only the report fields required for completion are staged; media and full
transcripts are never stored. Confirmed completion or authoritative terminal
rejection removes the staged report; transient failures retain it for retry for up to 24 hours. Startup and retry
sweep expired text while preserving the identifiers needed for reconciliation.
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
    MAX_PROVIDER_CALLS = 10000
    REPORT_TTL_SECONDS = 24 * 60 * 60
    def __init__(self, path):
        directory = os.path.dirname(os.path.abspath(path))
        info = os.stat(directory, follow_symlinks=False)
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
            raise ValueError('recovery directory must be private')
        self.lock = threading.RLock()
        self._provider_inflight = 0
        self._closing = False
        self._closed = False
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
            with self.db:
                self.db.execute('BEGIN IMMEDIATE')
                self.db.execute('CREATE TABLE IF NOT EXISTS staged (operation TEXT PRIMARY KEY, request TEXT NOT NULL, event TEXT NOT NULL, epoch INTEGER NOT NULL, report TEXT NOT NULL, expires_at INTEGER NOT NULL)')
                if 'expires_at' not in {row[1] for row in self.db.execute('PRAGMA table_info(staged)')}:
                    # Old outboxes have no creation time. Drop their report text while preserving
                    # the pending operation identity for authoritative Java reconciliation.
                    self.db.execute('ALTER TABLE staged ADD COLUMN expires_at INTEGER NOT NULL DEFAULT 0')
                self._expire_reports()
                self.db.execute("CREATE TABLE IF NOT EXISTS provider_usage (id TEXT PRIMARY KEY, model TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'UNKNOWN', prompt_tokens INTEGER, completion_tokens INTEGER, total_tokens INTEGER)")
                columns = {row[1] for row in self.db.execute('PRAGMA table_info(provider_usage)')}
                current = {'id', 'model', 'status', 'prompt_tokens', 'completion_tokens', 'total_tokens'}
                if columns != current:
                    if columns != current | {'operation', 'account', 'session'}:
                        raise ValueError('unsupported provider usage schema')
                    self.db.execute('ALTER TABLE provider_usage RENAME TO provider_usage_identity_legacy')
                    self.db.execute("CREATE TABLE provider_usage (id TEXT PRIMARY KEY, model TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'UNKNOWN', prompt_tokens INTEGER, completion_tokens INTEGER, total_tokens INTEGER)")
                    self.db.execute('INSERT INTO provider_usage SELECT id,model,status,prompt_tokens,completion_tokens,total_tokens FROM provider_usage_identity_legacy')
                    self.db.execute('DROP TABLE provider_usage_identity_legacy')
            self.db.commit()
            self.recoverable = {row[0] for row in self.db.execute('SELECT operation FROM pending')}
        except BaseException:
            try:
                if hasattr(self, 'db'):
                    self.db.close()
            finally:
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
            self.db.execute("""INSERT OR IGNORE INTO staged
                (operation,request,event,epoch,report,expires_at)
                VALUES (?,?,?,?,?,CAST(strftime('%s','now') AS INTEGER)+?)""",
                (operation, *values, self.REPORT_TTL_SECONDS))

    def defer_staged(self, operation):
        operation = str(uuid.UUID(operation))
        with self.lock:
            if not self.db.execute('SELECT 1 FROM staged WHERE operation=?', (operation,)).fetchone():
                raise ValueError('no staged report')
            self.recoverable.add(operation)

    def start_provider_call(self, operation, model):
        return self._begin_usage_record(str(uuid.UUID(operation)), model)

    def start_anonymous_provider_call(self, model):
        """For a separately authorized interview; create no diagnosis recovery identity."""
        return self._begin_usage_record(None, model)

    def _begin_usage_record(self, operation, model):
        if model not in ('mimo-v2.6-pro', 'mimo-v2.5-tts'):
            raise ValueError('unsupported provider model')
        call = str(uuid.uuid4())
        with self.lock:
            if self._closing:
                raise RuntimeError('recovery closing')
            with self.db:
                if self.db.execute('SELECT count(*) FROM provider_usage').fetchone()[0] >= self.MAX_PROVIDER_CALLS:
                    raise RuntimeError('provider usage ledger full')
                if operation is not None and not self.db.execute('SELECT 1 FROM pending WHERE operation=?', (operation,)).fetchone():
                    raise ValueError('unknown operation')
                self.db.execute('INSERT INTO provider_usage(id,model) VALUES (?,?)', (call, model))
            self._provider_inflight += 1
        return call

    def observe_provider_usage(self, call, usage):
        if not isinstance(usage, dict): return
        values = [usage.get(key) for key in ('prompt_tokens', 'completion_tokens', 'total_tokens')]
        if any(type(v) is not int or v < 0 or v > 2**63 - 1 for v in values) or values[0] + values[1] != values[2]: return
        with self.lock, self.db:
            self.db.execute("UPDATE provider_usage SET status='KNOWN',prompt_tokens=?,completion_tokens=?,total_tokens=? WHERE id=? AND status='UNKNOWN'", (*values, call))

    def export_provider_usage(self):
        """Snapshot for an external durable collector; no settlement is implied."""
        with self.lock:
            rows = self.db.execute('SELECT id,model,status,prompt_tokens,completion_tokens,total_tokens FROM provider_usage ORDER BY id').fetchall()
        keys = ('id', 'model', 'status', 'prompt_tokens', 'completion_tokens', 'total_tokens')
        return [dict(zip(keys, row)) for row in rows]

    def ack_provider_usage(self, records):
        """Remove known entries only after the caller confirms durable export."""
        if not isinstance(records, list) or len(records) > self.MAX_PROVIDER_CALLS:
            raise ValueError('invalid export acknowledgement')
        keys = ('id', 'model', 'status', 'prompt_tokens', 'completion_tokens', 'total_tokens')
        if any(not isinstance(r, dict) or set(r) != set(keys) or r['status'] != 'KNOWN' or not isinstance(r['id'], str) for r in records):
            raise ValueError('invalid export acknowledgement')
        normalized = [(str(uuid.UUID(r['id'])), *(r[key] for key in keys[1:])) for r in records]
        with self.lock, self.db:
            for record in normalized:
                row = self.db.execute('SELECT id,model,status,prompt_tokens,completion_tokens,total_tokens FROM provider_usage WHERE id=?', (record[0],)).fetchone()
                if row is not None and row != record:
                    raise ValueError('provider usage changed since export')
            for record in normalized:
                self.db.execute("DELETE FROM provider_usage WHERE id=? AND status='KNOWN'", (record[0],))

    def _expire_reports(self):
        self.db.execute("DELETE FROM staged WHERE expires_at <= CAST(strftime('%s','now') AS INTEGER)")

    def retry_pending(self, api):
        with self.lock, self.db:
            self._expire_reports()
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
            self._closing = True
            self._close_if_idle()

    def finish_provider_call(self):
        with self.lock:
            self._provider_inflight -= 1
            self._close_if_idle()

    def _close_if_idle(self):
        if self._closing and not self._provider_inflight and not self._closed:
            self.db.close()
            self.owner.close()
            self._closed = True
