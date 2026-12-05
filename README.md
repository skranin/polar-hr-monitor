# Polar H10 Heart Rate Monitor

A small personal Android app (plus a Mac command-line script) that talks **directly** to a
Polar H10 chest strap over Bluetooth. No Polar account, no cloud, no sign-in: the data stays on
your phone until you export it.

It was built for one phone (a Samsung Galaxy Z Fold 7) and is not published to any store, but it
should work on any Android 16+ phone with Bluetooth LE.

> Not affiliated with or endorsed by Polar Electro. "Polar" and "H10" are used only to name the
> sensor this app works with.

## Screenshots

| Live view | Records | Record: heart rate |
|---|---|---|
| <img src="docs/screenshots/home.png" width="240"> | <img src="docs/screenshots/records.png" width="240"> | <img src="docs/screenshots/record_chart.png" width="240"> |

| Record: zones | Record: HRV and breathing | Export |
|---|---|---|
| <img src="docs/screenshots/record_zones.png" width="240"> | <img src="docs/screenshots/record_stats.png" width="240"> | <img src="docs/screenshots/export.png" width="240"> |

## What it does

- **Live view**: heart rate (big number, beating heart), current heart-rate zone, breathing rate,
  sensor battery and connection status.
- **Recording**: one tap to start/stop. While recording, the app saves:
  - heart rate (≈1/s) and beat-to-beat RR intervals,
  - raw ECG (130 Hz, µV),
  - accelerometer (25 Hz), used to estimate breathing rate.
- **Runs in the background**: recording continues with the screen off or while you use other apps,
  until you stop it or exit the app. Data is written to disk as it arrives, so
  multi-day recordings don't fill memory.
- **No gaps when the phone is out of range**: while recording, the strap also keeps its own
  copy of every beat (RR intervals) in its memory. When the phone is back in range, the app
  downloads that copy and fills the gap in heart rate and HRV, and the recording stays one record.
  If the phone is out of range (or the app was closed) when you press Stop, the gap is filled the
  next time the strap connects. Raw ECG and motion (and so breathing) can't be stored on the
  strap, so those keep their gaps. Details below.
- **Keep screen on** toggle for workouts.
- **Exit**: the power button on the home screen (or Exit in the notification) closes the app
  completely: it saves a recording in progress (asks first), finishes the strap's backup,
  disconnects from the strap and stops, so nothing keeps running in the background.
- **Records**: list of sessions (date and time), each with an activity icon you can change
  (general, running, wrestling, yoga, weight lifting). A record shows:
  - heart-rate chart over coloured zone bands, with a scrubber,
  - time in each heart-rate zone (zones are 50–100 % of your max HR, default 190, adjustable).
    The max goes up by itself when a recording goes higher for at least 5 seconds, so a single
    wrong reading from a loose strap can't raise it,
  - HRV: RMSSD, SDNN, pNN50, mean RR,
  - breathing rate (average / min / max, and how much of the session it could be measured).
- **Deleting**: one record from its screen; several by long-pressing in the list (with Select
  all); or all of them from the list's menu. Always asks first.
- **Export**: one ZIP per record, or for a date range (all, last 7/30 days, this/last year,
  custom). Records are kept on the phone by default, or can be deleted after a successful
  export. Every export contains everything, with absolute timestamps on every row:

  | File | Contents |
  |---|---|
  | `summary.csv` | one row per record: times, duration, activity, HR stats, HRV, breathing |
  | `heart_rate.csv` | every HR reading, RR intervals, skin contact |
  | `hrv.csv` | RMSSD per window |
  | `breathing.csv` | breathing rate per 30 s window, with status (ok / moving / unclear) |
  | `ecg/ecg_<id>.csv` | raw ECG in µV |
  | `accelerometer/acc_<id>.csv` | raw accelerometer in milli-g |

## Notes on the measurements

- **HRV** uses RR intervals from the strap; beats outside 300–2000 ms or more than 20 % away from
  the local median are dropped as artifacts.
- **Breathing** is estimated from chest movement and only works when you are still (sitting, lying,
  sleeping). During exercise it reports "moving" instead of guessing.
- None of this is a medical device.

## How gap filling works

The H10 can record one session of RR intervals (about 20 hours) into its own memory, even with
no phone connected. The app uses this as a backup:

1. **Start recording**: the app also starts the strap's internal RR recording.
2. **Out of range**: the live graph pauses; the strap keeps recording.
3. **Back in range**: after 30 s of fresh live beats, the app stops the strap's recording,
   downloads it, fills the gap, and starts a new one. Restarting at each download (and every
   12 h anyway) keeps the strap's memory from filling up on long recordings.
4. The strap's copy has no timestamps, only a list of beat-to-beat intervals. Every heart
   rhythm is irregular, so the last 10 live beats before the gap and the first 10 after it are
   found in the copy by their pattern. The beats in between are the missing ones; their timing
   is stretched slightly so they end exactly at the live beat after the gap.

While recording, a line under REC shows the backup state (for example "Sensor backup on · last
gap filled (35 beats)"). Recovered beats are kept in `hr_filled.csv` during the recording and
merged into `hr.csv` when it stops. The first time, Android may ask to pair with the strap:
accept it.

## Using the app

1. Put on the strap (moisten the electrodes) and open the app. It finds the first nearby
   `Polar …` sensor and connects; the battery level appears when connected.
2. Press **Start recording**. Press **Stop recording** when done.
3. **Show records** opens the list. Tap a record for details, tap its icon to set the activity,
   use the share icon to export it, or the bin to delete it. Long-press records to select and
   delete several.
4. When done, tap the **power button** on the home screen (or **Exit** in the notification) to
   close the app completely and free the sensor.

## Building and installing

Requirements: Android Studio or the Android SDK (compile SDK 37), JDK 17+, a phone with USB
debugging enabled.

```sh
cd android
./gradlew assembleDebug                 # build
./gradlew testDebugUnitTest             # unit tests (parsers, HRV, breathing, export, gap filling)
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Create `android/local.properties` with `sdk.dir=/path/to/Android/sdk` if Gradle can't find the SDK.

## Mac script

`h10_monitor.py` is a minimal macOS/desktop tool that streams heart rate and, optionally, raw ECG to
the terminal or CSV files.

```sh
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
.venv/bin/python h10_monitor.py --scan                     # list nearby BLE devices
.venv/bin/python h10_monitor.py                            # heart rate
.venv/bin/python h10_monitor.py --ecg                      # heart rate + raw ECG
.venv/bin/python h10_monitor.py --csv hr.csv --ecg-csv ecg.csv
```

## How it talks to the sensor

- Heart rate and RR intervals: the standard Bluetooth Heart Rate Service (`0x180D` / `0x2A37`).
- Battery: Battery Service (`0x180F`).
- ECG and accelerometer: Polar's PMD service (`FB005C80-02E7-F387-1CAD-8ACD2D8DF0C8`), started with
  the documented PMD control-point commands.
- The strap's internal recording (gap filling): Polar's simple file transfer protocol (PS-FTP,
  service `0xFEEE`), with a minimal protobuf encoder/decoder.

The Polar SDK library is not used. The PS-FTP part (`Psftp.kt`) was written from the protocol as
implemented in the [Polar BLE SDK](https://github.com/polarofficial/polar-ble-sdk),
Copyright © Polar Electro Oy, used under the Polar SDK license.

## Project layout

```
android/app/src/main/java/dev/hrmonitor/
  HeartRateMonitor.kt   BLE connection, GATT queue, streams
  HrParser.kt           Heart Rate Measurement parser
  PmdParser.kt          Polar PMD commands and ECG/accelerometer frames
  Recorder.kt           writes a recording to disk while it runs
  SensorService.kt      foreground service that keeps the sensor connected
  Psftp.kt              PS-FTP framing and messages for the strap's internal recording
  StrapBackup.kt        keeps a backup on the strap and downloads it after dropouts
  GapFill.kt            lines the strap's beats up with the live ones and fills gaps
  Analysis.kt           HRV and breathing estimation
  RecordStore.kt        record folders, metadata, loading
  Summaries.kt          cached per-record statistics
  Exporter.kt           ZIP export (runs in ExportService)
  AppExit.kt            closes the app completely (save, finish backup, disconnect, stop)
  ui/                   Jetpack Compose screens
h10_monitor.py          Mac script
```

## License

MIT, see [LICENSE](LICENSE).
