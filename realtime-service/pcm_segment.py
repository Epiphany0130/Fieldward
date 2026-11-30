"""Bounded, in-memory PCM accumulator for the experimental local harness."""
from mimo_turn import MimoTurnCoordinator


class PcmSegment:
    MAX_BYTES = MimoTurnCoordinator.MAX_PCM_BYTES

    def __init__(self, encoding, sample_rate, channels):
        if (encoding, sample_rate, channels) != ('pcm_s16le', 16000, 1):
            raise ValueError('unsupported audio format')
        self._data = bytearray()

    def __len__(self):
        return len(self._data)

    def append(self, chunk):
        if not isinstance(chunk, bytes) or not chunk or len(self._data) + len(chunk) > self.MAX_BYTES:
            raise ValueError('invalid PCM chunk')
        self._data.extend(chunk)

    def clear(self):
        self._data.clear()

    def take(self):
        try:
            if not self._data or len(self._data) % 2:
                raise ValueError('invalid PCM segment')
            return bytes(self._data)
        finally:
            self.clear()
