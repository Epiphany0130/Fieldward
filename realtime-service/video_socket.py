"""Loopback-only synthetic frame test endpoint; not for deployment."""
import asyncio
import base64
import binascii
import json

from video_fake import VideoFakeSession
from websocket_transport import WebSocketTransport


class VideoSocket(WebSocketTransport):
    def __init__(self, secret, authority, clock):
        super().__init__(secret, None, clock, authority=authority)

    async def _session(self, reader, writer):
        video = VideoFakeSession(self.authority, clock=self.clock)
        try:
            message = await self._read(reader, 5)
            if set(message) != {'type', 'account_id', 'session_id', 'grant', 'mode'} or message['type'] != 'open':
                raise ValueError
            capabilities = video.begin(message['account_id'], message['session_id'], message['grant'], message['mode'])
            await self._send(writer, {'type': 'opened', 'capabilities': capabilities})
            while True:
                remaining = video.deadline - self.clock()
                if remaining <= 0:
                    raise ValueError
                message = await self._read(reader, min(remaining, self.idle_timeout))
                if self.clock() >= video.deadline:
                    raise ValueError
                if message == {'type': 'close'} or message == {'type': 'interrupt'}:
                    await self._send(writer, {'type': 'closed'})
                    break
                if set(message) != {'type', 'width', 'height', 'data'} or message['type'] != 'frame' or not isinstance(message['data'], str):
                    raise ValueError
                pixels = base64.b64decode(message['data'], validate=True)
                advice = video.frame(pixels, message['width'], message['height'])
                del pixels, message
                await self._send(writer, {'type': 'advice', **advice})
        except (ValueError, TypeError, KeyError, binascii.Error, json.JSONDecodeError, asyncio.TimeoutError, ConnectionError):
            try:
                await self._send(writer, {'type': 'error'})
            except ConnectionError:
                pass
        except EOFError:
            pass
        finally:
            video.close()
