package com.drums.kit;

import android.content.Context;
import android.media.midi.MidiDevice;
import android.media.midi.MidiDeviceInfo;
import android.media.midi.MidiInputPort;
import android.media.midi.MidiManager;
import android.media.midi.MidiOutputPort;
import android.media.midi.MidiReceiver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Приём USB-MIDI от Pico (ноты -> пэды) и отправка SysEx подсветки.
 *
 * Карта нот (как в doc/drumkit.html и будущей прошивке):
 * 42 хэт, 44 педаль хэта, 48 том1, 50 том2, 47 том3, 51 райд,
 * 38 малый, 41 пол-том1, 43 пол-том2, 60 перкуссия.
 *
 * SysEx подсветки: F0 7D 01 pad r g b F7.
 */
public class MidiBridge {

    private static final String TAG = "DrumsKit";
    public static final byte[] SYSEX_HDR = {(byte) 0xF0, 0x7D, 0x01};

    public interface Listener {
        void onPad(int pad, int velocity, boolean on);
        void onStatus(String status);
    }

    private static final Map<Integer, Integer> NOTE_TO_PAD = new HashMap<>();
    static {
        NOTE_TO_PAD.put(42, 0);
        NOTE_TO_PAD.put(44, 1);
        NOTE_TO_PAD.put(48, 2);
        NOTE_TO_PAD.put(50, 3);
        NOTE_TO_PAD.put(47, 4);
        NOTE_TO_PAD.put(51, 5);
        NOTE_TO_PAD.put(38, 6);
        NOTE_TO_PAD.put(41, 7);
        NOTE_TO_PAD.put(43, 8);
        NOTE_TO_PAD.put(60, 9);
    }

    private final MidiManager midiManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private MidiDevice openDevice;
    private MidiInputPort outPort;   // порт для отправки в устройство (SysEx)
    private MidiOutputPort inPort;   // порт, из которого принимаем
    private byte lastStatus = 0;
    private int data0 = -1;
    private boolean opened = false;

    private final MidiReceiver receiver = new MidiReceiver() {
        @Override
        public void onSend(byte[] msg, int offset, int count, long timestamp) throws IOException {
            parse(msg, offset, count);
        }
    };

    private final MidiManager.DeviceCallback deviceCallback =
            new MidiManager.DeviceCallback() {
                @Override
                public void onDeviceAdded(MidiDeviceInfo device) { if (!opened) openFirst(); }
                @Override
                public void onDeviceRemoved(MidiDeviceInfo device) {
                    if (openDevice != null && openDevice.getInfo().getId() == device.getId()) {
                        closeDevice();
                        openFirst();
                    }
                }
            };

    public MidiBridge(Context ctx, Listener listener) {
        this.midiManager = (MidiManager) ctx.getSystemService(Context.MIDI_SERVICE);
        this.listener = listener;
        if (midiManager != null) {
            midiManager.registerDeviceCallback(deviceCallback, handler);
        }
    }

    public void start() {
        if (midiManager == null) {
            listener.onStatus("MIDI API недоступен");
            return;
        }
        openFirst();
    }

    /** Повторный поиск устройства — например, после подключения кабеля. */
    public void rescan() {
        if (midiManager != null && !opened) openFirst();
    }

    public void stop() {
        if (midiManager != null) {
            try { midiManager.unregisterDeviceCallback(deviceCallback); } catch (Exception ignored) { }
        }
        closeDevice();
    }

    private void openFirst() {
        if (opened || midiManager == null) return;
        MidiDeviceInfo[] devs = midiManager.getDevices();
        if (devs == null || devs.length == 0) {
            listener.onStatus("Pico не найдена — вставьте USB-MIDI");
            return;
        }
        MidiDeviceInfo candidate = pickDevice(devs);
        if (candidate == null) {
            listener.onStatus("USB-MIDI: найдены устройства, но не Pico/Drums");
            return;
        }
        final MidiDeviceInfo info = candidate;
        midiManager.openDevice(info, device -> {
            if (device == null) {
                listener.onStatus("Не удалось открыть MIDI-устройство");
                return;
            }
            openDevice = device;
            try {
                MidiOutputPort op = device.openOutputPort(0);
                if (op != null) {
                    op.connect(receiver);
                    inPort = op;
                }
            } catch (Exception e) {
                Log.w(TAG, "openOutputPort failed", e);
            }
            try {
                MidiInputPort ip = device.openInputPort(0);
                if (ip != null) outPort = ip;
            } catch (Exception e) {
                Log.w(TAG, "openInputPort failed", e);
            }
            opened = true;
            listener.onStatus("USB-MIDI: " + info.getProperties().getString(MidiDeviceInfo.PROPERTY_NAME,
                    "подключено") + " — играйте");
        }, handler);
    }

    /**
     * Выбирает USB-MIDI устройство Pico. Приоритет — имя Drums/Pico,
     * но подойдёт любое USB-MIDI устройство с входным и выходным портами.
     * Виртуальные и Bluetooth MIDI-устройства пропускаем.
     */
    private static MidiDeviceInfo pickDevice(MidiDeviceInfo[] devs) {
        MidiDeviceInfo fallback = null;
        for (MidiDeviceInfo info : devs) {
            if (info.getType() != MidiDeviceInfo.TYPE_USB) continue;
            if (info.getInputPortCount() < 1 || info.getOutputPortCount() < 1) continue;
            String name = info.getProperties().getString(MidiDeviceInfo.PROPERTY_NAME, "");
            String lc = name.toLowerCase();
            if (lc.contains("drums") || lc.contains("pico")) return info;
            if (fallback == null) fallback = info;
        }
        return fallback;
    }

    private void closeDevice() {
        opened = false;
        try { if (inPort != null) inPort.disconnect(receiver); } catch (Exception ignored) { }
        try { if (outPort != null) outPort.close(); } catch (Exception ignored) { }
        try { if (openDevice != null) openDevice.close(); } catch (Exception ignored) { }
        inPort = null;
        outPort = null;
        openDevice = null;
        listener.onStatus("USB-MIDI: отключено");
    }

    private void parse(byte[] msg, int offset, int count) {
        for (int i = offset; i < offset + count; i++) {
            int b = msg[i] & 0xFF;
            if (b >= 0xF0) {
                // служебные и SysEx не разбираем
                if (b == 0xF0) { data0 = -1; }
                continue;
            }
            if ((b & 0x80) != 0) {
                lastStatus = (byte) b;
                data0 = -1;
                continue;
            }
            int status = lastStatus & 0xF0;
            if (status == 0x90 || status == 0x80) {
                if (data0 < 0) {
                    data0 = b;
                } else {
                    int note = data0;
                    int vel = b;
                    data0 = -1;
                    boolean on = (status == 0x90 && vel > 0);
                    Integer pad = NOTE_TO_PAD.get(note);
                    if (pad != null) listener.onPad(pad, vel, on);
                }
            } else if (status == 0xB0) {
                if (data0 < 0) data0 = b; else data0 = -1;
            }
        }
    }

    /** Вспышка подсветки на Pico. Если порта нет — тихо ничего. */
    public void sendPadColor(int pad, int r, int g, int b) {
        if (outPort == null) return;
        byte[] sx = {
                (byte) 0xF0, 0x7D, 0x01,
                (byte) (pad & 0x0F),
                (byte) (Math.max(0, Math.min(127, r))),
                (byte) (Math.max(0, Math.min(127, g))),
                (byte) (Math.max(0, Math.min(127, b))),
                (byte) 0xF7
        };
        try {
            outPort.send(sx, 0, sx.length, -1);
        } catch (IOException ignored) { }
    }
}
