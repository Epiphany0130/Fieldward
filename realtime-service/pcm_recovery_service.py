"""Explicitly enabled loopback-only diagnosis harness; not a production service."""
import asyncio
import concurrent.futures
import weakref
import time
import math

from authorization import GrantAuthority
from diagnosis_recovery import DiagnosisRecovery
from diagnosis_session import DiagnosisSession
from fake_provider import FakeProvider
from pcm_websocket import PcmWebSocketTransport


class LocalPcmDiagnosisService:
    def __init__(self, secret, api, coordinator_factory, planner_factory, recovery_path,
                 *, test_only=False, clock=time.time, startup_timeout=5, renewal_interval=None):
        if test_only is not True or not math.isfinite(startup_timeout) or startup_timeout <= 0 or (renewal_interval is not None and (not math.isfinite(renewal_interval) or renewal_interval <= 0)):
            raise ValueError('explicit local test opt-in required')
        self.api, self.path, self.timeout = api, recovery_path, startup_timeout
        self.authority = GrantAuthority(secret, clock=clock)
        self.recovery = None
        self._closed = False
        self._starting = None
        self.diagnoses = weakref.WeakSet()
        def create():
            session = DiagnosisSession(secret, api, FakeProvider(), planner_factory(),
                                       api.finish_diagnosis, clock=clock,
                                       authority=self.authority, recovery=self.recovery)
            self.diagnoses.add(session)
            return session
        self.transport = PcmWebSocketTransport(secret, coordinator_factory, clock=clock,
                                               authority=self.authority, diagnosis_factory=create)
        self.transport.renew_interval = renewal_interval

    async def start(self):
        if self._closed or self._starting is not None or self.recovery is not None:
            raise RuntimeError('service unavailable')
        self._starting = asyncio.current_task()
        recovery = None
        try:
            recovery = DiagnosisRecovery(self.path)
            executor = concurrent.futures.ThreadPoolExecutor(max_workers=1)
            future = executor.submit(recovery.retry_pending, self.api)
            task = asyncio.wrap_future(future)
            try:
                if not await asyncio.wait_for(asyncio.shield(task), self.timeout):
                    raise RuntimeError('startup recovery pending')
            except BaseException:
                future.add_done_callback(lambda _, store=recovery: store.close())
                executor.shutdown(wait=False)
                recovery = None
                raise
            executor.shutdown(wait=False)
            if self._closed:
                raise RuntimeError('service closed')
            self.recovery = recovery
            server = await self.transport.start()
            if self._closed:
                raise RuntimeError('service closed')
            return server
        except BaseException:
            await self.transport.close()
            if recovery is not None:
                self.recovery = recovery
                self._release_if_settled()
            raise
        finally:
            self._starting = None

    async def close(self):
        self._closed = True
        starting = self._starting
        if starting is not None and starting is not asyncio.current_task():
            starting.cancel()
            await asyncio.gather(starting, return_exceptions=True)
        await self.transport.close()
        self._release_if_settled()

    def _release_if_settled(self):
        # In-flight workers can outlive disconnect; retain exclusive ownership.
        if self.recovery is not None and all(d.is_settled() for d in self.diagnoses):
            self.recovery.close()
            self.recovery = None
