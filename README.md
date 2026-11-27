# Bluetooth Audio Plugin for Kiosk Satellite

A native plugin for [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite) that exposes a Home Assistant `switch` for every paired Bluetooth audio device (headphones, earbuds, speakers) so you can connect and disconnect A2DP audio from Home Assistant or Kiosk Satellite dashboards.

![Bluetooth Audio Plugin for Kiosk Satellite](docs/banner_small.jpg)

---

## What it does

- **Automatic Audio Device Discovery**: Scans paired Bluetooth devices on the Android device and filters for audio peripherals (`Major.AUDIO_VIDEO`, `Service.AUDIO`, or A2DP/HFP/Headset UUIDs), ignoring non-audio devices.
- **Per-Device Home Assistant Switches**: Publishes a `switch` entity (`bt_<mac>`) for each paired audio device with real-time connection state updates via `BluetoothA2dp` broadcasts.
- **Active Device Sensor**: Publishes a `text_sensor` (`Active Audio Device`) reporting the currently connected Bluetooth audio device (`None` when disconnected).
- **Optional Per-Device State Sensors**: When enabled in settings, publishes a `text_sensor` (`bt_<mac>_state`) for each paired audio device reporting `connected`, `connecting`, `disconnecting`, or `disconnected`.
- **Dashboard Commands (`ks://`)**: Supports `ks://plugin/kiosk-satellite-bt-audio/connect`, `/disconnect`, and `/toggle` (with an optional `/<Name_or_MAC>` argument to target a specific paired device).

## Settings

- **Expose per-device state sensors** (*Bluetooth*, default `false`): When enabled, publishes an extra Home Assistant `text_sensor` per paired audio device showing its detailed A2DP connection state (`connected`, `connecting`, `disconnecting`, `disconnected`).
- **Refresh paired audio devices** (*Bluetooth* button): Rescans paired Bluetooth audio devices and updates the published Home Assistant entities.
- **Status summary**: Displays the list of detected paired audio devices and their current connection state directly in the plugin settings page.

## Data & Privacy

- **100% local**: All Bluetooth discovery, A2DP profile control, and state updates run locally on the Android device.
- **No external servers**: Device names, MAC addresses, and connection states are only shared with your local Home Assistant instance through Kiosk Satellite's plugin entity bridge.

## Compatibility

- **Minimum Android version**: Requires **Android 7.0+ (API 24)**. Older Android versions are not supported.
- **Android 7 – 11**: Supported (tested on Android 10).
- **Android 12+**:
  - Requires the **Nearby devices** (`BLUETOOTH_CONNECT`) permission granted to Kiosk Satellite to list and read paired Bluetooth devices.
  - Programmatic A2DP `connect` / `disconnect` uses Android's `BluetoothA2dp` profile APIs, which may be blocked on some Android 12+ devices or ROMs due to OS hidden-API or `BLUETOOTH_PRIVILEGED` restrictions.

## Installation

### Community Plugins (Recommended)

Bluetooth Audio Plugin for Kiosk Satellite can be installed from [Community Plugins](https://kiosksatellite.com/plugins/). Use the button below to open it in Kiosk Satellite:

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=tibohlami/kiosk-satellite-plugin-btaudio)

Or search for `Bluetooth Audio` in **Settings > Plugin Manager > Browse plugins** in Kiosk Satellite.

### Manual

1. Open **Settings > Plugin Manager** in Kiosk Satellite and turn on **Enable Plugins**.
2. Choose **Add plugin**, paste `https://github.com/tibohlami/kiosk-satellite-plugin-btaudio` and choose **Preview**.
3. Review the plugin and choose **Trust and install**.

## Disclaimer

This project is an independent community plugin and is not affiliated with, authorized, maintained, sponsored, or endorsed by Bluetooth SIG, Home Assistant, or Kiosk Satellite. All trademarks and registered trademarks are the property of their respective owners.

## Building

Requires Java 8+ and an Android SDK with `build-tools` installed:

```bash
python3 package_plugin.py
```

The packaged plugin ZIP will be generated in `dist/kiosk-satellite-bt-audio-1.0.0.zip`.

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
See [NOTICE](NOTICE) for non-affiliation and attribution details.
