"""Explicitly enabled loopback-only diagnosis harness; not a production service."""
import asyncio
import concurrent.futures
import weakref
import time
import math

from authorization import GrantAuthority, SharedGrantAuthority
from diagnosis_recovery import DiagnosisRecovery
from diagnosis_session import DiagnosisSession
from fake_provider import FakeProvider
from pcm_websocket import PcmWebSocketTransport


class _LazyPlanner:
    """Do not invoke an injected provider factory until Java grants the call."""
    def __init__(self, factory):
        self.factory, self.provider = factory, None

    def __getattr__(self, name):
        if self.provider is None:
            from diagnosis_session import _claimed_providers, _provider_lock
            provider = self.factory()
            if not callable(getattr(provider, 'clear', None)):
                raise ValueError('provider must implement clear')
            try:
                with _provider_lock:
                    if provider in _claimed_providers:
                        raise ValueError('provider already claimed')
                    _claimed_providers.add(provider)
            except TypeError:
                raise ValueError('provider must be independently owned') from None
            self.provider = provider
        return getattr(self.provider, name)

    def clear(self):
        if self.provider is not None:
            self.provider.clear()


class LocalPcmDiagnosisService:
    def __init__(self, secret, api, coordinator_factory, planner_factory, recovery_path,
                 *, test_only=False, clock=time.time, startup_timeout=5, renewal_interval=None, retry_interval=1, shared_admission=False, metered_post=None, local_video=False, fixture_answers=None):
        if test_only is not True or not math.isfinite(startup_timeout) or startup_timeout <= 0 or not math.isfinite(retry_interval) or retry_interval <= 0 or (renewal_interval is not None and (not math.isfinite(renewal_interval) or renewal_interval <= 0)):
            raise ValueError('explicit local test opt-in required')
        if local_video and (not shared_admission or metered_post is not None):
            raise ValueError('local video requires synthetic audio and shared admission')
        self.api, self.path, self.timeout = api, recovery_path, startup_timeout
        self.authority = SharedGrantAuthority(secret, api, clock=clock) if shared_admission is True else GrantAuthority(secret, clock=clock)
        self.recovery = None
        self._closed = False
        self._starting = None
        self._retry_interval, self._retry_task, self._retry_future, self._retry_executor = retry_interval, None, None, None
        self.diagnoses = weakref.WeakSet()
        def create():
            if metered_post is not None:
                from metered_provider import MeteredProvider
                from mimo_diagnosis_planner import MimoDiagnosisPlanner
                holder = []
                planner = _LazyPlanner(lambda: MimoDiagnosisPlanner(MeteredProvider(metered_post, self.recovery, lambda: holder[0].operation,
                                                before_call=lambda: holder[0].provider_request_permit()), test_only=True))
            else:
                planner = _LazyPlanner(planner_factory)
            session = DiagnosisSession(secret, api, FakeProvider(), planner,
                                       api.finish_diagnosis, clock=clock,
                                       authority=self.authority, recovery=self.recovery)
            if metered_post is not None: holder.append(session)
            self.diagnoses.add(session)
            return session
        def metered_turn(session):
            from metered_provider import MeteredProvider
            from mimo_diagnosis_turn import MimoDiagnosisTurn
            return MimoDiagnosisTurn(MeteredProvider(metered_post, self.recovery, lambda: session.operation,
                                     before_call=session.provider_request_permit), test_only=True)
        self.transport = PcmWebSocketTransport(secret, coordinator_factory, clock=clock,
                                               authority=self.authority, diagnosis_factory=create, local_video=local_video, fixture_answers=fixture_answers,
                                               diagnosis_coordinator_factory=metered_turn if metered_post is not None else None)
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
            self._retry_executor = concurrent.futures.ThreadPoolExecutor(max_workers=1)
            self._retry_task = asyncio.create_task(self._retry_loop())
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
        if self._retry_task is not None:
            self._retry_task.cancel()
            await asyncio.gather(self._retry_task, return_exceptions=True)
            self._retry_task = None
        if self._retry_executor is not None:
            self._retry_executor.shutdown(wait=False)
            self._retry_executor = None
        await self.transport.close()
        self._release_if_settled()

    async def _retry_loop(self):
        loop = asyncio.get_running_loop()
        while not self._closed:
            await asyncio.sleep(self._retry_interval)
            if self._closed or self.recovery is None:
                break
            self._retry_future = self._retry_executor.submit(self.recovery.retry_pending, self.api)
            def finished(_):
                if self._closed:
                    try: loop.call_soon_threadsafe(self._release_if_settled)
                    except RuntimeError: self._release_if_settled()
            self._retry_future.add_done_callback(finished)
            try:
                await asyncio.shield(asyncio.wrap_future(self._retry_future))
            except Exception:
                pass

    def _release_if_settled(self):
        # In-flight workers can outlive disconnect; retain exclusive ownership.
        if self.recovery is not None and (self._retry_future is None or self._retry_future.done()) and all(d.is_settled() for d in self.diagnoses):
            self.recovery.close()
            self.recovery = None
