#!/usr/bin/env python3
"""Minimal Polar H10 heart rate + ECG monitor for macOS.

Talks to the sensor directly over Bluetooth LE. No Polar account or app needed.
  - Heart rate + RR intervals: standard Heart Rate Service (0x180D)
  - Raw ECG (130 Hz, microvolts): Polar Measurement Data (PMD) service

Usage:
    python h10_monitor.py                      # stream heart rate
    python h10_monitor.py --ecg                # heart rate + raw ECG
    python h10_monitor.py --csv hr.csv --ecg --ecg-csv ecg.csv
    python h10_monitor.py --scan               # list nearby BLE devices
"""

from __future__ import annotations

import argparse
import asyncio
import csv
import sys
from datetime import datetime

from bleak import BleakClient, BleakScanner

HR_MEASUREMENT = "00002a37-0000-1000-8000-00805f9b34fb"
BATTERY_LEVEL = "00002a19-0000-1000-8000-00805f9b34fb"

# Polar Measurement Data (PMD) service
PMD_CONTROL = "fb005c81-02e7-f387-1cad-8acd2d8df0c8"
PMD_DATA = "fb005c82-02e7-f387-1cad-8acd2d8df0c8"

ECG_RATE_HZ = 130
MEAS_ECG = 0x00
# Start ECG: op 0x02 (start), type ECG,
#   setting 0x00 (sample rate) count 1 value 130,
#   setting 0x01 (resolution)  count 1 value 14 bits
START_ECG = bytearray([0x02, MEAS_ECG, 0x00, 0x01, 0x82, 0x00, 0x01, 0x01, 0x0E, 0x00])
STOP_ECG = bytearray([0x03, MEAS_ECG])

PMD_ERRORS = {
    0: "success", 1: "invalid op code", 2: "invalid measurement type",
    3: "not supported", 4: "invalid length", 5: "invalid parameter",
    6: "already in state", 7: "invalid resolution", 8: "invalid sample rate",
    9: "invalid range", 10: "invalid MTU", 11: "invalid number of channels",
    12: "invalid state", 13: "device in charger",
}


def now_iso() -> str:
    return datetime.now().isoformat(timespec="milliseconds")


def parse_hr(data: bytearray):
    """Parse a Heart Rate Measurement (0x2A37) notification."""
    flags = data[0]
    hr_16bit = flags & 0x01
    contact_supported = flags & 0x04
    contact_detected = bool(flags & 0x02)
    energy_present = flags & 0x08
    rr_present = flags & 0x10

    i = 1
    if hr_16bit:
        bpm = int.from_bytes(data[i:i + 2], "little")
        i += 2
    else:
        bpm = data[i]
        i += 1

    if energy_present:
        i += 2

    rr_ms = []
    if rr_present:
        while i + 1 < len(data):
            rr = int.from_bytes(data[i:i + 2], "little")
            rr_ms.append(round(rr / 1024 * 1000))  # units of 1/1024 s
            i += 2

    contact = contact_detected if contact_supported else None
    return bpm, rr_ms, contact


def parse_ecg(data: bytearray):
    """Parse a PMD data frame carrying ECG.

    Layout: [type:1][timestamp ns:8][frame type:1][samples: 3 bytes each, signed µV]
    The timestamp belongs to the last sample in the frame.
    Returns (timestamps_ns, samples_uv) or None if not an ECG frame.
    """
    if len(data) < 10 or data[0] != MEAS_ECG:
        return None
    frame_ts = int.from_bytes(data[1:9], "little")
    frame_type = data[9]
    if frame_type != 0x00:
        raise ValueError(f"unsupported ECG frame type 0x{frame_type:02x}")

    payload = data[10:]
    samples = [
        int.from_bytes(payload[k:k + 3], "little", signed=True)
        for k in range(0, len(payload) - 2, 3)
    ]
    step = 1e9 / ECG_RATE_HZ
    n = len(samples)
    timestamps = [round(frame_ts - (n - 1 - k) * step) for k in range(n)]
    return timestamps, samples


async def scan():
    print("Scanning for 10 s...")
    devices = await BleakScanner.discover(timeout=10.0)
    for d in sorted(devices, key=lambda d: d.name or "~"):
        print(f"  {d.address}  {d.name or '(no name)'}")


async def find_h10(timeout: float = 15.0):
    print("Looking for a Polar H10 (wear the strap, moisten electrodes)...")
    return await BleakScanner.find_device_by_filter(
        lambda d, adv: (d.name or "").startswith("Polar H10"),
        timeout=timeout,
    )


class PmdControl:
    """Sends PMD control-point commands and waits for the matching response."""

    def __init__(self, client: BleakClient):
        self.client = client
        self._pending: asyncio.Future | None = None

    def on_response(self, _, data: bytearray):
        # Response: [0xF0][op code][measurement type][error code][more]...
        if data and data[0] == 0xF0 and self._pending and not self._pending.done():
            self._pending.set_result(bytes(data))

    async def send(self, cmd: bytearray, timeout: float = 5.0) -> bytes:
        self._pending = asyncio.get_running_loop().create_future()
        await self.client.write_gatt_char(PMD_CONTROL, cmd, response=True)
        resp = await asyncio.wait_for(self._pending, timeout)
        if len(resp) < 4 or resp[1] != cmd[0]:
            raise RuntimeError(f"unexpected PMD response: {resp.hex()}")
        if resp[3] != 0:
            raise RuntimeError(
                f"PMD error {resp[3]} ({PMD_ERRORS.get(resp[3], 'unknown')})")
        return resp


async def run(csv_path: str | None, ecg: bool, ecg_csv_path: str | None):
    device = await find_h10()
    if device is None:
        print("No Polar H10 found. Is it worn and not connected to another app?")
        sys.exit(1)

    print(f"Found {device.name} [{device.address}], connecting...")

    files = []

    def open_csv(path, header):
        f = open(path, "w", newline="")
        files.append(f)
        w = csv.writer(f)
        w.writerow(header)
        return f, w

    hr_out = open_csv(csv_path, ["timestamp", "bpm", "rr_ms", "contact"]) if csv_path else None
    ecg_out = open_csv(ecg_csv_path, ["host_time", "sensor_ns", "ecg_uv"]) if ecg_csv_path else None

    def on_hr(_, data: bytearray):
        bpm, rr, contact = parse_hr(data)
        ts = now_iso()
        contact_s = {True: "ok", False: "NO CONTACT", None: "?"}[contact]
        rr_s = ", ".join(str(r) for r in rr) or "-"
        print(f"{ts[11:]}  HR {bpm:3d} bpm   RR [{rr_s}] ms   contact: {contact_s}")
        if hr_out:
            f, w = hr_out
            w.writerow([ts, bpm, ";".join(map(str, rr)), contact])
            f.flush()

    ecg_total = 0

    def on_pmd_data(_, data: bytearray):
        nonlocal ecg_total
        try:
            parsed = parse_ecg(data)
        except ValueError as e:
            print(f"ECG: {e}")
            return
        if parsed is None:
            return
        timestamps, samples = parsed
        ecg_total += len(samples)
        ts = now_iso()
        print(f"{ts[11:]}  ECG {len(samples):3d} samples  "
              f"range [{min(samples):6d}, {max(samples):6d}] µV  total {ecg_total}")
        if ecg_out:
            f, w = ecg_out
            w.writerows([ts, t, s] for t, s in zip(timestamps, samples))
            f.flush()

    try:
        async with BleakClient(device) as client:
            print("Connected.")
            try:
                battery = await client.read_gatt_char(BATTERY_LEVEL)
                print(f"Battery: {battery[0]}%")
            except Exception as e:
                print(f"Battery read failed: {e}")

            await client.start_notify(HR_MEASUREMENT, on_hr)

            pmd = None
            if ecg:
                pmd = PmdControl(client)
                features = await client.read_gatt_char(PMD_CONTROL)
                if len(features) < 2 or not (features[1] & 0x01):
                    print(f"Sensor does not report ECG support (features {features.hex()})")
                    pmd = None
                else:
                    await client.start_notify(PMD_CONTROL, pmd.on_response)
                    await client.start_notify(PMD_DATA, on_pmd_data)
                    try:
                        await pmd.send(START_ECG)
                    except RuntimeError as e:
                        if "already in state" not in str(e):
                            raise
                    print(f"ECG streaming at {ECG_RATE_HZ} Hz.")

            print("Streaming. Ctrl+C to stop.\n")
            try:
                while client.is_connected:
                    await asyncio.sleep(1)
                print("Sensor disconnected.")
            finally:
                if client.is_connected:
                    if pmd:
                        try:
                            await pmd.send(STOP_ECG)
                        except Exception:
                            pass
                    await client.stop_notify(HR_MEASUREMENT)
    finally:
        for f in files:
            f.close()


def main():
    p = argparse.ArgumentParser(description=__doc__,
                                formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--scan", action="store_true", help="list nearby BLE devices")
    p.add_argument("--csv", help="write heart rate readings to this CSV file")
    p.add_argument("--ecg", action="store_true", help="also stream raw ECG (130 Hz)")
    p.add_argument("--ecg-csv", help="write ECG samples to this CSV file (implies --ecg)")
    args = p.parse_args()
    ecg = args.ecg or bool(args.ecg_csv)
    try:
        asyncio.run(scan() if args.scan else run(args.csv, ecg, args.ecg_csv))
    except KeyboardInterrupt:
        print("\nStopped.")


if __name__ == "__main__":
    main()
