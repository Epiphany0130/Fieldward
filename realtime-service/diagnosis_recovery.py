"""Local-test-only crash recovery. Stores operation identities, never media or reports."""
import fcntl
import os
import sqlite3
import stat
import threading
import uuid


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
            self.db.execute('CREATE TABLE IF NOT EXISTS pending (operation TEXT PRIMARY KEY, account INTEGER NOT NULL, session TEXT NOT NULL)')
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
            self.db.execute('DELETE FROM pending WHERE operation = ?', (operation,))
            self.recoverable.discard(operation)

    def retry_pending(self, api):
        with self.lock:
            rows = [row for row in self.db.execute('SELECT account, session, operation FROM pending')
                    if row[2] in self.recoverable]
        for account, session, operation in rows:
            try:
                result = api.cancel_diagnosis_operation(account, session, operation)
                if isinstance(result, dict) and ((result.get('cancelled') is True) != (result.get('completed') is True)):
                    self.forget(operation)
            except Exception:
                continue
        with self.lock:
            return not self.recoverable

    def close(self):
        with self.lock:
            self.db.close()
            self.owner.close()
