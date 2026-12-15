/*
 * Drums Kit — прошивка Raspberry Pi Pico (RP2040)
 * 10 пьезо-пэдов через CD74HC4067 -> USB-MIDI (Note On/Off) + WS2812B (SysEx).
 *
 * Пины (как в doc/drumkit.html и doc/system.png):
 *   CD74HC4067: S0..S3 = GP2..GP5, E (enable, active low) = GND, SIG = GP26/ADC0
 *   WS2812B DIN = GP0 (через 470 Ом)
 *   Встроенный LED = GP25
 *
 * Протокол с Android-приложением:
 *   Pico -> телефон: Note On 0x90 note vel, Note Off 0x80 note 0
 *     ноты по каналам C0..C9: 42, 44, 48, 50, 47, 51, 38, 41, 43, 60
 *   телефон -> Pico: SysEx F0 7D 01 pad r g b F7 (цвет пэда, r/g/b 0..127)
 *
 * Сборка: Arduino IDE (плата "Raspberry Pi Pico", USB Stack = Pico SDK),
 * либо arduino-cli compile --fqbn rp2040:rp2040:rpipico firmware/drums_pico
 */

#include <Arduino.h>
#include <MIDIUSB.h>
#include <Adafruit_NeoPixel.h>

// ---------- пины ----------
static const uint8_t PIN_MUX_S0 = 2;
static const uint8_t PIN_MUX_S1 = 3;
static const uint8_t PIN_MUX_S2 = 4;
static const uint8_t PIN_MUX_S3 = 5;
static const uint8_t PIN_ADC     = 26; // ADC0
static const uint8_t PIN_LED_DIN = 0;  // WS2812B DIN
static const uint8_t PIN_LED_BUILTIN = LED_BUILTIN;

static const uint8_t NUM_PADS = 10;
static const uint8_t NUM_LEDS = 10;    // по светодиоду на пэд; лента может быть длиннее — лишние погаснут

// Ноты для каналов C0..C9 (та же карта, что в приложении и в MidiBridge.java)
static const uint8_t PAD_NOTES[NUM_PADS] = {42, 44, 48, 50, 47, 51, 38, 41, 43, 60};
static const uint8_t PAD_COLORS[NUM_PADS][3] = {
    {66, 211, 232}, {66, 211, 232}, {255, 201, 74}, {255, 201, 74}, {255, 201, 74},
    {185, 140, 240}, {239, 106, 155}, {95, 217, 138}, {95, 217, 138}, {185, 140, 240}
};

// ---------- параметры детектора ----------
// Порог по АЦП (0..4095). Реальный удар по сетке обычно даёт сотни-тысячи отсчётов;
// начинать с 100, потом подгонять под конкретный пьезо.
static const uint16_t HIT_THRESHOLD = 100;
// Пик, соответствующий velocity = 127 (дальше клэмп). 3400 ~ 2.7 В на АЦП.
static const uint16_t PEAK_FULL = 3400;
// Минимальная пауза между ударами по одному пэду, мс
static const uint32_t RETRIGGER_MS = 35;
// Сколько ждём спада после превышения порога, чтобы поймать пик, мкс
static const uint32_t PEAK_WINDOW_US = 3000;
// Длительность ноты (Note Off), мс
static const uint32_t NOTE_LEN_MS = 30;

Adafruit_NeoPixel strip(NUM_LEDS, PIN_LED_DIN, NEO_GRB + NEO_KHZ800);

struct Pad {
    bool active;
    uint32_t triggerUs;
    int peak;
    uint32_t lastHitMs;
    uint32_t noteOffMs;
    bool noteOffPending;
    uint8_t note;
    uint8_t color[3];
    uint32_t ledOffMs;
};

static Pad pads[NUM_PADS];

// ---------- SysEx ----------
static uint8_t sxBuf[32];
static uint8_t sxLen = 0;
static bool sxIn = false;

static void selectChannel(uint8_t ch) {
    digitalWrite(PIN_MUX_S0, (ch >> 0) & 1);
    digitalWrite(PIN_MUX_S1, (ch >> 1) & 1);
    digitalWrite(PIN_MUX_S2, (ch >> 2) & 1);
    digitalWrite(PIN_MUX_S3, (ch >> 3) & 1);
}

static uint8_t peakToVelocity(int peak) {
    if (peak <= HIT_THRESHOLD) return 1;
    long v = 1 + (long)(peak - HIT_THRESHOLD) * 126L / (PEAK_FULL - HIT_THRESHOLD);
    if (v > 127) v = 127;
    return (uint8_t)v;
}

static void midiNoteOn(uint8_t note, uint8_t vel) {
    midiEventPacket_t p = {0x09, 0x90, note, vel};
    MidiUSB.sendMIDI(p);
}

static void midiNoteOff(uint8_t note) {
    midiEventPacket_t p = {0x08, 0x80, note, 0};
    MidiUSB.sendMIDI(p);
}

static void setPadColor(uint8_t pad, uint8_t r, uint8_t g, uint8_t b) {
    if (pad >= NUM_PADS) return;
    pads[pad].color[0] = r;
    pads[pad].color[1] = g;
    pads[pad].color[2] = b;
    // Вспышка на время удара: цвет пришёл из приложения после Note On.
    pads[pad].ledOffMs = millis() + 250;
}

static void handleSysEx() {
    // F0 7D 01 pad r g b F7 -> в буфере без F0/F7: 7D 01 pad r g b
    if (sxLen >= 6 && sxBuf[0] == 0x7D && sxBuf[1] == 0x01) {
        uint8_t pad = sxBuf[2];
        uint8_t r = sxBuf[3] * 2; // 0..127 -> 0..254
        uint8_t g = sxBuf[4] * 2;
        uint8_t b = sxBuf[5] * 2;
        setPadColor(pad, r, g, b);
    }
}

static void feedSysExByte(uint8_t c) {
    if (c == 0xF0) { sxIn = true; sxLen = 0; return; }
    if (c == 0xF7) {
        if (sxIn) { sxIn = false; handleSysEx(); }
        return;
    }
    if (sxIn && sxLen < sizeof(sxBuf)) sxBuf[sxLen++] = c;
}

static void pollMidi() {
    // Читаем USB-MIDI пакеты и разбираем поток байт: нужен только SysEx.
    while (MidiUSB.available()) {
        midiEventPacket_t pkt;
        if (!MidiUSB.readPacket((uint8_t *)&pkt)) break;
        uint8_t cin = pkt.header & 0x0F;
        switch (cin) {
            case 0x4: // SysEx start/continue: байты 1..3
                feedSysExByte(pkt.byte1);
                feedSysExByte(pkt.byte2);
                feedSysExByte(pkt.byte3);
                break;
            case 0x5: // SysEx ends with 1 byte
                feedSysExByte(pkt.byte1);
                break;
            case 0x6: // SysEx ends with 2 bytes
                feedSysExByte(pkt.byte1);
                feedSysExByte(pkt.byte2);
                break;
            case 0x7: // SysEx ends with 3 bytes
                feedSysExByte(pkt.byte1);
                feedSysExByte(pkt.byte2);
                feedSysExByte(pkt.byte3);
                break;
            case 0xF: // одиночный системный байт
                feedSysExByte(pkt.byte1);
                break;
            default:
                break;
        }
    }
}

static void updateLeds(uint32_t now) {
    for (uint8_t i = 0; i < NUM_LEDS; i++) {
        uint8_t r = 0, g = 0, b = 0;
        if (i < NUM_PADS) {
            if (pads[i].active) {
                r = pads[i].color[0]; g = pads[i].color[1]; b = pads[i].color[2];
            } else if (pads[i].ledOffMs > now) {
                // плавное гашение после вспышки (~150 мс)
                uint32_t left = pads[i].ledOffMs - now;
                uint8_t k = (left > 150) ? 255 : (uint8_t)(left * 255 / 150);
                r = (uint8_t)(pads[i].color[0] * k / 255);
                g = (uint8_t)(pads[i].color[1] * k / 255);
                b = (uint8_t)(pads[i].color[2] * k / 255);
            }
        }
        strip.setPixelColor(i, strip.Color(r, g, b));
    }
    strip.show();
}

void setup() {
    MidiUSB.setName("DrumsKit Pico");
    MidiUSB.begin();

    pinMode(PIN_MUX_S0, OUTPUT);
    pinMode(PIN_MUX_S1, OUTPUT);
    pinMode(PIN_MUX_S2, OUTPUT);
    pinMode(PIN_MUX_S3, OUTPUT);
    pinMode(PIN_LED_BUILTIN, OUTPUT);
    analogReadResolution(12);

    strip.begin();
    strip.clear();
    strip.show();

    for (uint8_t i = 0; i < NUM_PADS; i++) {
        pads[i].active = false;
        pads[i].triggerUs = 0;
        pads[i].peak = 0;
        pads[i].lastHitMs = 0;
        pads[i].noteOffMs = 0;
        pads[i].noteOffPending = false;
        pads[i].note = PAD_NOTES[i];
        pads[i].color[0] = PAD_COLORS[i][0];
        pads[i].color[1] = PAD_COLORS[i][1];
        pads[i].color[2] = PAD_COLORS[i][2];
        pads[i].ledOffMs = 0;
    }
}

void loop() {
    uint32_t nowMs = millis();

    // --- скан 10 каналов мультиплексора ---
    for (uint8_t ch = 0; ch < NUM_PADS; ch++) {
        selectChannel(ch);
        // небольшое время на установление ключа и зарядку C1 (100 пФ)
        delayMicroseconds(2);
        int v = analogRead(PIN_ADC);
        uint32_t nowUs = micros();
        Pad &p = pads[ch];

        if (!p.active) {
            if (v > HIT_THRESHOLD && (uint32_t)(nowMs - p.lastHitMs) >= RETRIGGER_MS) {
                p.active = true;
                p.triggerUs = nowUs;
                p.peak = v;
            }
        } else {
            if (v > p.peak) p.peak = v;
            uint32_t elapsed = (uint32_t)(nowUs - p.triggerUs);
            // Конец удара: спало почти вдвое от пика (не раньше 1 мс, чтобы
            // не поймать впадину между полуволнами резонанса), либо вышло окно.
            bool done = (v < p.peak / 2 && elapsed > 1000) || (elapsed >= PEAK_WINDOW_US);
            if (done) {
                uint8_t vel = peakToVelocity(p.peak);
                midiNoteOn(p.note, vel);
                p.noteOffPending = true;
                p.noteOffMs = nowMs + NOTE_LEN_MS;
                p.lastHitMs = nowMs;
                p.ledOffMs = nowMs + 250;
                p.active = false;
            }
        }
    }

    // --- Note Off по таймеру ---
    for (uint8_t i = 0; i < NUM_PADS; i++) {
        if (pads[i].noteOffPending && (int32_t)(nowMs - pads[i].noteOffMs) >= 0) {
            midiNoteOff(pads[i].note);
            pads[i].noteOffPending = false;
        }
    }

    // --- SysEx подсветки из приложения ---
    pollMidi();

    // --- светодиоды: не чаще 50 раз/с, чтобы не тормозить скан АЦП ---
    static uint32_t lastLedMs = 0;
    if (nowMs - lastLedMs >= 20) {
        lastLedMs = nowMs;
        updateLeds(nowMs);
    }

    // --- встроенный LED: мигает, пока USB-MIDI не подключён ---
    static uint32_t lastBlink = 0;
    if (nowMs - lastBlink > 500) {
        lastBlink = nowMs;
        digitalWrite(PIN_LED_BUILTIN, MidiUSB.connected() ? HIGH : !digitalRead(PIN_LED_BUILTIN));
    }
}
