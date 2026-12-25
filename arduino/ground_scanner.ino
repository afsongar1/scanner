/*
  Ground Scanner - Arduino Nano firmware
  ---------------------------------------
  Reads the Lugatek EMS-100 fluxgate magnetometer (confirmed from its
  datasheet) on two analog pins, tracks a rolling baseline of the
  ambient field, and streams how far the live reading has moved away
  from that baseline over the HC-05 Bluetooth module.

  All "what color", "how sensitive", "when to vibrate" decisions are
  made on the phone (so you can tune them live without re-flashing the
  Arduino). This sketch's only job is to send a clean, continuous
  deviation number.

  EMS-100 datasheet summary:
    - Supply: 5VDC, ~20mA
    - Measuring range: +/-100 uT
    - Sensitivity: 1V per 50uT, output swings up to +/-2.5V
    - OUT is measured RELATIVE TO REF OUT (its own reference voltage
      pin), not relative to GND - so we read both pins and subtract.
    - SYNC is only used when syncing multiple sensors together; leave
      it unconnected for a single-sensor setup.

  HC-05 is now wired to a SOFTWARE serial port (pins D2/D3) instead of
  the hardware Serial (D0/D1). This means you no longer need to
  disconnect the Bluetooth wires every time you upload new code - the
  USB programming serial (D0/D1) is now completely free. USB debug
  prints (Serial.println) still work as before, separately, over USB.

  Note: using SoftwareSerial does NOT remove the need for the voltage
  divider on HC-05's RXD pin - that is a physical electrical
  protection (HC-05's RX pin is only 3.3V tolerant, the Nano's output
  pins are 5V), and no code can substitute for it. It just moves which
  two pins need the divider.

  Wiring:
    EMS-100 OUT     -> Arduino A0
    EMS-100 REF OUT -> Arduino A1
    EMS-100 SYNC    -> not connected (single-sensor setup)
    EMS-100 5VDC    -> Arduino 5V
    EMS-100 GND     -> Arduino GND

    HC-05 VCC   -> Arduino 5V
    HC-05 GND   -> Arduino GND
    HC-05 TXD   -> Arduino D2 (SoftwareSerial RX)
    HC-05 RXD   -> Arduino D3 (SoftwareSerial TX) -- through a voltage
                   divider (e.g. 1k + 2k resistors), same reason as
                   before, just on D3 now instead of D1.

  Protocol sent over Bluetooth (one line per sample, ~20 samples/sec):
    V:<signed int>\n

    This is the raw ADC deviation (OUT - REF OUT, baseline-subtracted)
    from the calibrated "nothing nearby" state. The app takes its
    absolute value and scales it by the sensitivity slider to decide
    the color and whether to vibrate.

  On startup the sketch spends ~3 seconds averaging the sensor to find
  the baseline. Keep the sensor away from metal while it boots, or send
  'C' over Bluetooth at any time (the app's "Recalibrate" button does
  this) to recalibrate on demand.
*/

#include <SoftwareSerial.h>

const int BT_RX_PIN = 2;  // to HC-05 TXD
const int BT_TX_PIN = 3;  // to HC-05 RXD (through the voltage divider)
SoftwareSerial bluetooth(BT_RX_PIN, BT_TX_PIN);

const int SENSOR_OUT_PIN = A0;
const int SENSOR_REF_PIN = A1;

const int SAMPLE_INTERVAL_MS = 50;    // ~20 samples/sec - smooth enough for a live gradient
const int BASELINE_SAMPLES   = 200;   // ~3s of averaging at startup (15ms apart)

// A light moving average smooths out sensor noise without adding
// noticeable lag, so the color doesn't flicker.
const float SMOOTHING = 0.3;  // 0 = no smoothing, 1 = no update at all
float smoothedDeviation = 0;

float baseline = 0;   // calibrated baseline of (OUT - REF OUT)
unsigned long lastSampleTime = 0;

int readDifference() {
  // OUT and REF OUT are both analog; read them back-to-back so they're
  // as close in time as possible, then subtract.
  int out = analogRead(SENSOR_OUT_PIN);
  int ref = analogRead(SENSOR_REF_PIN);
  return out - ref;
}

void calibrateBaseline() {
  long sum = 0;
  for (int i = 0; i < BASELINE_SAMPLES; i++) {
    sum += readDifference();
    delay(15);
  }
  baseline = sum / (float)BASELINE_SAMPLES;
  smoothedDeviation = 0;
}

void setup() {
  Serial.begin(9600);      // USB, for debugging from your computer
  bluetooth.begin(9600);   // match your HC-05's configured baud rate
  pinMode(SENSOR_OUT_PIN, INPUT);
  pinMode(SENSOR_REF_PIN, INPUT);

  Serial.println("BOOT");
  calibrateBaseline();
  Serial.println("READY");
}

void loop() {
  // Let the app request a fresh calibration at any time.
  if (bluetooth.available() > 0) {
    char c = bluetooth.read();
    if (c == 'C' || c == 'c') {
      calibrateBaseline();
      bluetooth.println("CAL_OK");
    }
  }

  unsigned long now = millis();
  if (now - lastSampleTime >= SAMPLE_INTERVAL_MS) {
    lastSampleTime = now;

    float deviation = readDifference() - baseline;
    smoothedDeviation = SMOOTHING * smoothedDeviation + (1 - SMOOTHING) * deviation;

    bluetooth.print("V:");
    bluetooth.println((int)smoothedDeviation);
  }
}
