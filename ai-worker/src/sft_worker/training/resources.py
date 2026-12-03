"""Coordinate workers that share the same physical GPU devices and lock directory."""

import asyncio
from contextvars import ContextVar
import fcntl
import os
from pathlib import Path
import re
from contextlib import ExitStack

assigned_devices = ContextVar("assigned_devices", default=None)


class DevicePool:
    def __init__(self):
        self.devices = [
            x.strip() for x in os.getenv("SFT_GPU_DEVICES", "").split(",") if x.strip()
        ]
        if len(set(self.devices)) != len(self.devices) or any(
            not re.fullmatch(r"[A-Za-z0-9-]+", x) for x in self.devices
        ):
            raise ValueError("SFT_GPU_DEVICES requires distinct device identifiers")
        self.directory = Path(os.getenv("SFT_GPU_LOCK_DIR", "/tmp/sft-master-gpu"))
        self.active = {}
        self.waiting = {}

    async def acquire(self, owner, count=1, check_wait=None):
        if not self.devices:
            return ExitStack(), None
        if not 1 <= count <= len(self.devices):
            raise ValueError("requested device count exceeds worker capacity")
        self.directory.mkdir(parents=True, exist_ok=True)
        self.waiting[owner] = count
        try:
            while True:
                with ExitStack() as handles:
                    selected = []
                    for device in self.devices:
                        stream = (self.directory / device).open("a")
                        try:
                            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        except BlockingIOError:
                            stream.close()
                            continue
                        handles.callback(stream.close)
                        selected.append(device)
                        if len(selected) == count:
                            self.active[owner] = selected
                            handles.callback(self.active.pop, owner, None)
                            return handles.pop_all(), ",".join(selected)
                if check_wait:
                    await check_wait()
                await asyncio.sleep(0.5)
        finally:
            self.waiting.pop(owner, None)
