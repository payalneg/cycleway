#!/usr/bin/env python3
"""
Cycleway BLE map-frame receiver — macOS test harness.

Connects to a Cycleway Android peripheral, subscribes to the FRAME characteristic,
reassembles chunks into a JPEG/PNG image and saves it to disk (and optionally
displays it live via OpenCV).

Requirements:
    pip install bleak pillow
    pip install opencv-python   # optional, for --show

Usage:
    python3 ble_frame_receiver.py                    # auto-scan + save frames
    python3 ble_frame_receiver.py --show             # also display window
    python3 ble_frame_receiver.py --addr <UUID>      # connect by macOS device UUID
    python3 ble_frame_receiver.py --res 420 360 --interval 2000 --fmt JPEG

Protocol (must stay in sync with BleMapStreamer.java):
    Service UUID:  0000b13e-0000-1000-8000-00805f9b34fb
    FRAME char:    0000b13f-0000-1000-8000-00805f9b34fb  (NOTIFY)
    CONTROL char:  0000b140-0000-1000-8000-00805f9b34fb  (WRITE)

Chunk format (5-byte header + payload):
    [0]      frame_id      uint8 rolling 0..255
    [1..2]   chunk_idx     uint16 LE
    [3..4]   total_chunks  uint16 LE
    [5..]    raw JPEG/PNG bytes
"""

import argparse
import asyncio
import struct
import sys
import time
from pathlib import Path

from bleak import BleakClient, BleakScanner

SERVICE_UUID = "0000b13e-0000-1000-8000-00805f9b34fb"
FRAME_UUID   = "0000b13f-0000-1000-8000-00805f9b34fb"
CONTROL_UUID = "0000b140-0000-1000-8000-00805f9b34fb"

ADVERTISED_NAME = "Cycleway"
SCAN_TIMEOUT_S = 15.0


class FrameAssembler:
    def __init__(self, output_dir: Path, show: bool = False):
        self.output_dir = output_dir
        self.output_dir.mkdir(parents=True, exist_ok=True)
        self.cur_frame_id = None
        self.expected_chunks = 0
        self.received = {}
        self.received_count = 0
        self.last_complete_t = time.time()
        self.frames_done = 0
        self.show = show
        self._cv2 = None
        if show:
            try:
                import cv2  # noqa
                import numpy as np  # noqa
                self._cv2 = cv2
                self._np = np
                cv2.namedWindow("Cycleway", cv2.WINDOW_NORMAL)
            except ImportError:
                print("[!] opencv-python or numpy missing; install for --show", file=sys.stderr)
                self.show = False

    def feed(self, data: bytes):
        if len(data) < 5:
            print(f"[!] runt chunk len={len(data)}", file=sys.stderr)
            return
        frame_id = data[0]
        chunk_idx, total = struct.unpack_from("<HH", data, 1)
        payload = data[5:]

        if frame_id != self.cur_frame_id:
            # New frame — drop any partial previous one
            if self.cur_frame_id is not None and self.received_count != self.expected_chunks:
                print(f"[!] dropping frame {self.cur_frame_id}: "
                      f"got {self.received_count}/{self.expected_chunks}", file=sys.stderr)
            self.cur_frame_id = frame_id
            self.expected_chunks = total
            self.received = {}
            self.received_count = 0

        if chunk_idx not in self.received:
            self.received[chunk_idx] = payload
            self.received_count += 1

        if self.received_count == self.expected_chunks:
            self._emit_complete()

    def _emit_complete(self):
        parts = [self.received[i] for i in range(self.expected_chunks)]
        blob = b"".join(parts)
        dt = time.time() - self.last_complete_t
        self.last_complete_t = time.time()
        self.frames_done += 1

        ext = self._guess_ext(blob)
        path = self.output_dir / f"frame_{self.frames_done:05d}.{ext}"
        path.write_bytes(blob)
        print(f"[+] frame#{self.cur_frame_id} {len(blob)} B in {self.expected_chunks} chunks "
              f"({dt:.2f}s since last) → {path.name}")

        if self.show and self._cv2 is not None:
            try:
                arr = self._np.frombuffer(blob, dtype=self._np.uint8)
                img = self._cv2.imdecode(arr, self._cv2.IMREAD_COLOR)
                if img is not None:
                    self._cv2.imshow("Cycleway", img)
                    self._cv2.waitKey(1)
            except Exception as e:
                print(f"[!] display failed: {e}", file=sys.stderr)

        self.cur_frame_id = None
        self.received = {}
        self.received_count = 0
        self.expected_chunks = 0

    @staticmethod
    def _guess_ext(blob: bytes) -> str:
        if blob[:3] == b"\xff\xd8\xff":
            return "jpg"
        if blob[:8] == b"\x89PNG\r\n\x1a\n":
            return "png"
        return "bin"


async def find_device(addr_hint: str | None):
    if addr_hint:
        print(f"[*] connecting directly to {addr_hint}")
        return addr_hint
    print(f"[*] scanning for service {SERVICE_UUID} (name '{ADVERTISED_NAME}'), {SCAN_TIMEOUT_S}s …")
    devices = await BleakScanner.discover(timeout=SCAN_TIMEOUT_S, return_adv=True)
    for addr, (dev, adv) in devices.items():
        service_uuids = [u.lower() for u in (adv.service_uuids or [])]
        name = (adv.local_name or dev.name or "")
        if SERVICE_UUID in service_uuids or name == ADVERTISED_NAME:
            print(f"[+] found {name or '(no name)'} @ {addr}  rssi={adv.rssi}")
            return addr
    raise RuntimeError("No Cycleway peripheral found. "
                       "Make sure the Settings toggle is ON and the map view is open.")


async def run(args):
    addr = await find_device(args.addr)
    output_dir = Path(args.outdir).expanduser()
    assembler = FrameAssembler(output_dir, show=args.show)

    async with BleakClient(addr) as client:
        # Negotiating a larger MTU dramatically increases throughput
        # (chunk payload = MTU - 3 ATT - 5 header). On macOS bleak does this
        # implicitly via CoreBluetooth, so we just log what we got.
        try:
            mtu = client.mtu_size
            print(f"[*] connected. MTU={mtu} (chunk payload ≈ {max(1, mtu - 8)} B)")
        except Exception:
            print("[*] connected.")

        def cb(_char, data: bytearray):
            assembler.feed(bytes(data))

        await client.start_notify(FRAME_UUID, cb)
        print(f"[*] subscribed to FRAME. Saving frames to {output_dir}/")

        # Configure capture
        if args.res:
            cmd = f"RES {args.res[0]} {args.res[1]}".encode()
            await client.write_gatt_char(CONTROL_UUID, cmd, response=True)
            print(f"[*] sent: {cmd!r}")
        if args.interval:
            cmd = f"INT {args.interval}".encode()
            await client.write_gatt_char(CONTROL_UUID, cmd, response=True)
            print(f"[*] sent: {cmd!r}")
        if args.fmt:
            cmd = f"FMT {args.fmt}".encode()
            await client.write_gatt_char(CONTROL_UUID, cmd, response=True)
            print(f"[*] sent: {cmd!r}")
        if args.quality is not None:
            cmd = f"Q {args.quality}".encode()
            await client.write_gatt_char(CONTROL_UUID, cmd, response=True)
            print(f"[*] sent: {cmd!r}")

        await client.write_gatt_char(CONTROL_UUID, b"START", response=True)
        print("[*] sent: START. Press Ctrl+C to stop.")

        try:
            while True:
                await asyncio.sleep(1.0)
        except KeyboardInterrupt:
            print("\n[*] stopping…")
        finally:
            try:
                await client.write_gatt_char(CONTROL_UUID, b"STOP", response=True)
            except Exception:
                pass
            try:
                await client.stop_notify(FRAME_UUID)
            except Exception:
                pass


def main():
    p = argparse.ArgumentParser(description="Cycleway BLE frame receiver")
    p.add_argument("--addr", help="macOS device UUID (skip scan)")
    p.add_argument("--outdir", default="./ble_frames", help="output directory (default: ./ble_frames)")
    p.add_argument("--res", type=int, nargs=2, metavar=("W", "H"),
                   help="request resolution, e.g. --res 420 360")
    p.add_argument("--interval", type=int, help="frame interval in ms (default 3000)")
    p.add_argument("--fmt", choices=["JPEG", "PNG"], help="compression format")
    p.add_argument("--quality", type=int, help="JPEG quality 0..100")
    p.add_argument("--show", action="store_true", help="display frames live (requires opencv-python)")
    args = p.parse_args()

    try:
        asyncio.run(run(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
