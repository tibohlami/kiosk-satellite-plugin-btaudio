// SPDX-License-Identifier: Apache-2.0
package io.github.tibohlami.ksplugins.btaudio;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.ParcelUuid;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Kiosk Satellite plugin that exposes a Home Assistant switch for each paired
 * Bluetooth audio device (A2DP) and supports ks://plugin/... commands.
 */
public final class BtAudioPlugin implements KioskPlugin {
    private static final String SWITCH_PREFIX = "bt_";
    private static final String STATE_SENSOR_SUFFIX = "_state";
    private static final String SENSOR_ACTIVE_KEY = "bt_audio_device";
    private static final String SETTING_EXPOSE_STATE_SENSORS = "exposeDeviceStateSensors";
    private static final String UUID_A2DP_SINK = "0000110b-0000-1000-8000-00805f9b34fb";
    private static final String UUID_HANDSFREE = "0000111e-0000-1000-8000-00805f9b34fb";
    private static final String UUID_HEADSET = "00001108-0000-1000-8000-00805f9b34fb";
    private static final long ACTION_COOLDOWN_MS = 1500L;

    private PluginHost host;
    private Context appContext;
    private BluetoothAdapter adapter;
    private volatile BluetoothA2dp a2dpProxy;
    private volatile BluetoothHeadset headsetProxy;
    private volatile boolean proxyRequested = false;
    private volatile boolean exposeDeviceStateSensors = false;
    private volatile boolean stopped = false;
    private volatile String lastSyncError = null;
    private BroadcastReceiver btReceiver;
    private ExecutorService syncExecutor;

    private final Map<String, BluetoothDevice> switchKeyToDevice = new LinkedHashMap<>();
    private final Set<String> publishedKeys = new HashSet<>();
    private final Set<String> publishedStateSensorKeys = new HashSet<>();
    private final Map<String, Long> lastActionMsByAddress = new HashMap<>();

    private final BluetoothProfile.ServiceListener profileListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            try {
                if (stopped) {
                    if (adapter != null && proxy != null) {
                        try {
                            adapter.closeProfileProxy(profile, proxy);
                        } catch (Throwable ignored) {
                        }
                    }
                    return;
                }
                if (profile == BluetoothProfile.A2DP && proxy instanceof BluetoothA2dp) {
                    a2dpProxy = (BluetoothA2dp) proxy;
                    host.log("A2DP profile proxy connected");
                    scheduleSync();
                } else if (profile == BluetoothProfile.HEADSET && proxy instanceof BluetoothHeadset) {
                    headsetProxy = (BluetoothHeadset) proxy;
                    host.log("Headset profile proxy connected");
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onServiceDisconnected(int profile) {
            try {
                if (stopped) return;
                if (profile == BluetoothProfile.A2DP) {
                    a2dpProxy = null;
                    host.log("A2DP profile proxy disconnected");
                    scheduleSync();
                } else if (profile == BluetoothProfile.HEADSET) {
                    headsetProxy = null;
                    host.log("Headset profile proxy disconnected");
                }
            } catch (Throwable ignored) {
            }
        }
    };

    @Override
    public void start(PluginHost host, Map<String, Object> settings) throws Exception {
        this.host = host;
        this.stopped = false;
        this.proxyRequested = false;
        this.syncExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "BtAudioPlugin-Sync");
            t.setDaemon(true);
            return t;
        });
        applySettings(settings);
        this.appContext = resolveAppContext();
        this.adapter = resolveBluetoothAdapter(appContext);

        if (appContext == null || adapter == null) {
            host.status("Bluetooth adapter or Android context unavailable", true);
            return;
        }

        this.proxyRequested = adapter.getProfileProxy(appContext, profileListener, BluetoothProfile.A2DP);
        adapter.getProfileProxy(appContext, profileListener, BluetoothProfile.HEADSET);
        registerReceiver();
        syncDevicesAndStates();
    }

    @Override
    public void configure(Map<String, Object> settings) throws Exception {
        applySettings(settings);
        syncDevicesAndStates();
    }

    private void applySettings(Map<String, Object> settings) {
        boolean val = false;
        if (settings != null) {
            Object raw = settings.get(SETTING_EXPOSE_STATE_SENSORS);
            if (raw instanceof Boolean) {
                val = (Boolean) raw;
            } else if (raw != null) {
                val = Boolean.parseBoolean(String.valueOf(raw));
            }
        }
        this.exposeDeviceStateSensors = val;
    }

    @Override
    public void execute(String command, Map<String, Object> arguments) throws Exception {
        if ("connect".equals(command)) {
            performA2dpAction("connect", extractTargetOverride(arguments));
        } else if ("disconnect".equals(command)) {
            performA2dpAction("disconnect", extractTargetOverride(arguments));
        } else if ("toggle".equals(command)) {
            performA2dpAction("toggle", extractTargetOverride(arguments));
        }
    }

    @Override
    public void onEvent(String event, Map<String, Object> payload) throws Exception {
        if (event != null && event.startsWith("switch." + SWITCH_PREFIX) && payload != null) {
            String key = event.substring("switch.".length());
            BluetoothDevice dev;
            synchronized (this) {
                dev = switchKeyToDevice.get(key);
            }
            if (dev != null) {
                boolean on = Boolean.TRUE.equals(payload.get("on"));
                performA2dpActionOnDevice(on ? "connect" : "disconnect", dev);
            } else {
                host.log("Unknown Bluetooth switch key: " + key);
            }
        } else if ("settings.button".equals(event) && payload != null) {
            Object idObj = payload.get("id");
            String runId = payload.get("run") != null ? String.valueOf(payload.get("run")) : null;
            if ("refreshDevices".equals(idObj)) {
                int count = syncDevicesAndStates();
                if (runId != null) {
                    String err = lastSyncError;
                    if (err != null) {
                        host.setupResult(runId, "error", err);
                    } else {
                        host.setupResult(runId, "success", "Found " + count + " paired audio device(s).");
                    }
                }
            }
        }
    }

    @Override
    public void stop() throws Exception {
        stopped = true;
        if (appContext != null && btReceiver != null) {
            try {
                appContext.unregisterReceiver(btReceiver);
            } catch (Throwable ignored) {
            }
            btReceiver = null;
        }
        if (adapter != null && a2dpProxy != null) {
            try {
                adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dpProxy);
            } catch (Throwable ignored) {
            }
            a2dpProxy = null;
        }
        if (adapter != null && headsetProxy != null) {
            try {
                adapter.closeProfileProxy(BluetoothProfile.HEADSET, headsetProxy);
            } catch (Throwable ignored) {
            }
            headsetProxy = null;
        }
        proxyRequested = false;
        if (syncExecutor != null) {
            syncExecutor.shutdownNow();
            syncExecutor = null;
        }
        synchronized (this) {
            lastActionMsByAddress.clear();
        }
    }

    private void scheduleSync() {
        ExecutorService exec = this.syncExecutor;
        if (stopped || exec == null) return;
        try {
            exec.execute(() -> {
                try {
                    if (!stopped) {
                        syncDevicesAndStates();
                    }
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static String extractTargetOverride(Map<String, Object> arguments) {
        if (arguments == null) return null;
        Object argsObj = arguments.get("args");
        if (!(argsObj instanceof List<?>)) return null;
        List<?> list = (List<?>) argsObj;
        if (list.isEmpty() || list.get(0) == null) return null;
        String s = String.valueOf(list.get(0)).trim();
        return s.isEmpty() ? null : s;
    }

    private synchronized int syncDevicesAndStates() {
        if (stopped || host == null) return 0;
        StringBuilder discoveryErr = new StringBuilder();
        List<BluetoothDevice> audioDevices = getPairedAudioDevices(discoveryErr);
        BluetoothA2dp proxy = this.a2dpProxy;

        Set<String> currentKeys = new HashSet<>();
        Set<String> currentStateKeys = new HashSet<>();
        switchKeyToDevice.clear();

        List<String> activeNames = new ArrayList<>();
        StringBuilder statusSb = new StringBuilder();
        statusSb.append("Detected audio devices (").append(audioDevices.size()).append("):\n");

        for (BluetoothDevice d : audioDevices) {
            String key = toSwitchKey(d.getAddress());
            currentKeys.add(key);
            switchKeyToDevice.put(key, d);

            String name = safeDeviceName(d);

            int connState = BluetoothProfile.STATE_DISCONNECTED;
            if (proxy != null) {
                try {
                    connState = proxy.getConnectionState(d);
                } catch (Throwable ignored) {
                }
            }
            boolean connected = (connState == BluetoothProfile.STATE_CONNECTED);
            if (connected) {
                activeNames.add(name);
            }

            host.publishSwitch(key, name, connected);
            publishedKeys.add(key);

            if (exposeDeviceStateSensors) {
                String stateKey = key + STATE_SENSOR_SUFFIX;
                currentStateKeys.add(stateKey);
                host.publishTextSensor(stateKey, name + " State", formatConnectionState(connState));
                publishedStateSensorKeys.add(stateKey);
            }

            statusSb.append("• ").append(name)
                    .append(" (").append(d.getAddress()).append(")")
                    .append(connected ? " [Connected]" : "")
                    .append("\n");
        }

        // Remove switches for devices that are no longer paired
        List<String> toRemove = new ArrayList<>();
        for (String oldKey : publishedKeys) {
            if (!currentKeys.contains(oldKey)) {
                toRemove.add(oldKey);
            }
        }
        for (String oldKey : toRemove) {
            host.removeSwitch(oldKey);
            publishedKeys.remove(oldKey);
        }

        // Remove per-device state sensors when disabled or unpaired
        List<String> stateToRemove = new ArrayList<>();
        for (String oldStateKey : publishedStateSensorKeys) {
            if (!currentStateKeys.contains(oldStateKey)) {
                stateToRemove.add(oldStateKey);
            }
        }
        for (String oldStateKey : stateToRemove) {
            host.removeTextSensor(oldStateKey);
            publishedStateSensorKeys.remove(oldStateKey);
        }

        String activeValue = activeNames.isEmpty() ? "None" : String.join(", ", activeNames);
        if (activeValue.length() > 512) {
            activeValue = activeValue.substring(0, 512);
        }
        host.publishTextSensor(SENSOR_ACTIVE_KEY, "Active Audio Device", activeValue);
        if (discoveryErr.length() > 0 && audioDevices.isEmpty()) {
            String err = discoveryErr.toString();
            this.lastSyncError = err;
            host.status(err, true);
        } else if (audioDevices.isEmpty()) {
            this.lastSyncError = null;
            host.status("No paired Bluetooth audio devices found.", false);
        } else {
            this.lastSyncError = null;
            host.status(statusSb.toString().trim(), false);
        }
        return audioDevices.size();
    }

    private List<BluetoothDevice> getPairedAudioDevices(StringBuilder errorOut) {
        List<BluetoothDevice> result = new ArrayList<>();
        if (adapter == null) {
            if (errorOut != null) errorOut.append("Bluetooth adapter unavailable.");
            return result;
        }
        if (!adapter.isEnabled()) {
            if (errorOut != null) errorOut.append("Bluetooth is turned off.");
            return result;
        }
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (isAudioDevice(d)) {
                        result.add(d);
                    }
                }
            }
        } catch (Throwable t) {
            String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
            host.log("Failed to list bonded devices: " + msg);
            if (errorOut != null) {
                if (t instanceof SecurityException
                        || (t.getMessage() != null && t.getMessage().contains("BLUETOOTH_CONNECT"))) {
                    errorOut.append("Bluetooth permission required: enable Nearby devices (Bluetooth) for Kiosk Satellite in Settings > Device > Permissions Manager.");
                } else {
                    errorOut.append(t.getMessage() != null && !t.getMessage().isEmpty()
                            ? t.getMessage()
                            : t.getClass().getSimpleName());
                }
            }
        }
        return result;
    }

    private static boolean isAudioDevice(BluetoothDevice device) {
        try {
            BluetoothClass btClass = device.getBluetoothClass();
            if (btClass != null) {
                if (btClass.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO
                        || btClass.hasService(BluetoothClass.Service.AUDIO)
                        || btClass.hasService(BluetoothClass.Service.RENDER)) {
                    return true;
                }
            }
            ParcelUuid[] uuids = device.getUuids();
            if (uuids != null) {
                for (ParcelUuid u : uuids) {
                    String s = u.toString().toLowerCase(Locale.ROOT);
                    if (UUID_A2DP_SINK.equals(s) || UUID_HANDSFREE.equals(s) || UUID_HEADSET.equals(s)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String safeDeviceName(BluetoothDevice device) {
        if (device == null) return "Unknown";
        String address = "Unknown";
        try {
            if (device.getAddress() != null) {
                address = device.getAddress();
            }
        } catch (Throwable ignored) {
        }
        String raw = null;
        try {
            raw = device.getName();
        } catch (Throwable ignored) {
        }
        return sanitizeName(raw, address);
    }

    private static String sanitizeName(String raw, String fallback) {
        if (raw == null) return fallback;
        String cleaned = raw.replaceAll("[\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        if (cleaned.isEmpty()) return fallback;
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static String toSwitchKey(String mac) {
        String clean = mac == null ? "unknown" : mac.replaceAll("[^a-fA-F0-9]", "").toLowerCase(Locale.ROOT);
        return SWITCH_PREFIX + clean;
    }

    private static String formatConnectionState(int state) {
        switch (state) {
            case BluetoothProfile.STATE_CONNECTED:
                return "connected";
            case BluetoothProfile.STATE_CONNECTING:
                return "connecting";
            case BluetoothProfile.STATE_DISCONNECTING:
                return "disconnecting";
            case BluetoothProfile.STATE_DISCONNECTED:
            default:
                return "disconnected";
        }
    }

    private void performA2dpAction(String action, String query) {
        StringBuilder errOut = new StringBuilder();
        List<BluetoothDevice> devices = getPairedAudioDevices(errOut);
        BluetoothDevice target = null;
        if (query != null && !query.isEmpty()) {
            for (BluetoothDevice d : devices) {
                if (d.getAddress().equalsIgnoreCase(query)) {
                    target = d;
                    break;
                }
            }
            if (target == null) {
                for (BluetoothDevice d : devices) {
                    String devName = safeDeviceName(d);
                    if (devName.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT))) {
                        target = d;
                        break;
                    }
                }
            }
        } else if (!devices.isEmpty()) {
            BluetoothA2dp proxy = this.a2dpProxy;
            if (("disconnect".equals(action) || "toggle".equals(action)) && proxy != null) {
                for (BluetoothDevice d : devices) {
                    try {
                        int state = proxy.getConnectionState(d);
                        if (state == BluetoothProfile.STATE_CONNECTED
                                || state == BluetoothProfile.STATE_CONNECTING) {
                            target = d;
                            break;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (target == null && "disconnect".equals(action)) {
                    host.status("No Bluetooth audio device is currently connected", false);
                    return;
                }
            }
            if (target == null) {
                target = devices.get(0);
            }
        }

        if (target == null) {
            String safeQuery = query != null ? sanitizeName(query, "") : "";
            String err = errOut.length() > 0
                    ? "Error: " + errOut
                    : "Error: Paired audio device not found" + (!safeQuery.isEmpty() ? ": " + safeQuery : "");
            host.status(err, true);
            return;
        }
        performA2dpActionOnDevice(action, target);
    }

    private void performA2dpActionOnDevice(String action, BluetoothDevice device) {
        if (adapter == null || !adapter.isEnabled()) {
            host.status("Error: Bluetooth is unavailable or turned off", true);
            return;
        }
        BluetoothA2dp proxy = this.a2dpProxy;
        if (proxy == null) {
            if (!proxyRequested && appContext != null) {
                proxyRequested = adapter.getProfileProxy(appContext, profileListener, BluetoothProfile.A2DP);
            }
            host.status("Error: A2DP service not ready yet, try again in a second", true);
            return;
        }

        try {
            int state = proxy.getConnectionState(device);
            String name = safeDeviceName(device);
            String op = action;
            if ("toggle".equals(action)) {
                op = (state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING)
                        ? "disconnect" : "connect";
            }

            if (("connect".equals(op) && state == BluetoothProfile.STATE_CONNECTED)
                    || ("disconnect".equals(op) && state == BluetoothProfile.STATE_DISCONNECTED)) {
                host.log("Device " + name + " is already " + formatConnectionState(state) + "; resyncing state");
                syncDevicesAndStates();
                return;
            }

            if (("connect".equals(op) && state == BluetoothProfile.STATE_CONNECTING)
                    || ("disconnect".equals(op) && state == BluetoothProfile.STATE_DISCONNECTING)) {
                host.log("Ignoring " + op + " while " + name + " is " + formatConnectionState(state));
                host.status("Connection change already in progress for " + name + ".", false);
                return;
            }

            String addr = device.getAddress();
            String cooldownKey = addr != null ? (addr + ":" + op) : null;
            long now = SystemClock.elapsedRealtime();
            synchronized (this) {
                Long prev = cooldownKey != null ? lastActionMsByAddress.get(cooldownKey) : null;
                if (prev != null && (now - prev) < ACTION_COOLDOWN_MS) {
                    host.log("Ignoring rapid repeat " + op + " for " + name);
                    return;
                }
                if (cooldownKey != null) {
                    lastActionMsByAddress.put(cooldownKey, now);
                }
            }

            Method m = proxy.getClass().getMethod(op, BluetoothDevice.class);
            Object res = m.invoke(proxy, device);
            boolean ok = Boolean.TRUE.equals(res);
            if ("disconnect".equals(op)) {
                disconnectHeadsetIfConnected(device, name);
            }
            String msg = (ok ? "Requested " : "Failed ") + op + " for " + name;
            host.log(msg);
            host.status(msg, !ok);
            if (ok) {
                syncDevicesAndStates();
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            String rawMsg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            host.log("A2DP " + action + " exception: " + cause.getClass().getSimpleName() + ": " + rawMsg);
            String userMsg;
            if (cause instanceof SecurityException || rawMsg.contains("BLUETOOTH_PRIVILEGED") || rawMsg.contains("BLUETOOTH_CONNECT")) {
                if (rawMsg.contains("BLUETOOTH_PRIVILEGED")) {
                    userMsg = "Blocked by Android: this device restricts programmatic Bluetooth audio control.";
                } else {
                    userMsg = "Bluetooth permission required: enable Nearby devices (Bluetooth) for Kiosk Satellite in Settings > Device > Permissions Manager.";
                }
            } else {
                userMsg = "Error: " + rawMsg;
            }
            host.status(userMsg, true);
        }
    }

    private void disconnectHeadsetIfConnected(BluetoothDevice device, String name) {
        BluetoothHeadset hfp = this.headsetProxy;
        if (hfp == null) return;
        try {
            int hfpState = hfp.getConnectionState(device);
            if (hfpState == BluetoothProfile.STATE_CONNECTED
                    || hfpState == BluetoothProfile.STATE_CONNECTING) {
                Method m = hfp.getClass().getMethod("disconnect", BluetoothDevice.class);
                Object res = m.invoke(hfp, device);
                host.log("Headset disconnect for " + name + ": " + Boolean.TRUE.equals(res));
            }
        } catch (Throwable t) {
            host.log("Headset disconnect ignored for " + name + ": " + t.getMessage());
        }
    }

    private void registerReceiver() {
        if (appContext == null || btReceiver != null) return;
        btReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    if (stopped || intent == null) return;
                    String action = intent.getAction();
                    if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                            || BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)
                            || BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                        scheduleSync();
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        appContext.registerReceiver(btReceiver, filter);
    }

    private static BluetoothAdapter resolveBluetoothAdapter(Context context) {
        if (context == null) return null;
        try {
            Object svc = context.getSystemService(Context.BLUETOOTH_SERVICE);
            if (svc instanceof BluetoothManager) {
                return ((BluetoothManager) svc).getAdapter();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Context resolveAppContext() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object app = atClass.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                return (Context) app;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
