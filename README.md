<p align="center"><img src="docs/icon.svg" width="96" height="96" alt="Gemini xNC icon"></p>

<h1 align="center">Gemini xNC</h1>

<p align="center">
  <img alt="Version 2.3" src="https://img.shields.io/badge/version-2.4-1F1F1F">
  <img alt="Android 12+" src="https://img.shields.io/badge/Android-12%2B-3DDC84?logo=android&logoColor=white">
  <img alt="Bluetooth Classic + LE" src="https://img.shields.io/badge/Bluetooth-Classic%20%2B%20LE-0082FC?logo=bluetooth&logoColor=white">
  <a href="LICENSE"><img alt="MIT license" src="https://img.shields.io/badge/license-MIT-F2F2F2"></a>
</p>

<p align="center"><img src="docs/screenshot.jpg" width="360" alt="Gemini xNC on a phone: connection and battery line, Off, Cancellation and Transparency buttons, six EQ presets and six sliders"></p>


The Devialet Gemini app offers two noise modes for the Gemini II earbuds. The earbuds themselves support three.
For listeners who feel pressure in their ears with active noise cancellation enabled, this is a huge **problem**

Gemini xNC is an unofficial Android app that puts **Off** alongside **Noise Cancellation** and **Transparency**. Tapping **Off** sends a single byte (`01`) over Bluetooth to select the earbuds’ built-in neutral mode. The app also includes a six-band equalizer.

## Using Gemini xNC

You’ll need a phone running Android 12 or later and a pair of Devialet Gemini II earbuds paired with the phone. The first-generation Gemini is unsupported.

1. Close the Devialet app.
2. Connect the earbuds to your phone for audio.
3. Open Gemini xNC and grant the **Nearby devices** permission.

When it opens, Gemini xNC shows the last state it saw, connects to the earbuds, and reads the current noise mode, battery levels and equalizer settings. Anything that differs eases into place. It changes nothing until you tap a button. The header shows the left, right and case battery; the case level is only available while a bud is in it, otherwise it reads N/A. The menu button at the top right opens a log of everything the app did, which you can copy. The earbuds may switch back to noise cancellation after you put them in the case. If they do, open Gemini xNC and tap **Off** again.

You can switch between **Off**, **Transparency**, and **Noise Cancellation** while music is playing. The six-band equalizer comes with six presets. You can also adjust each band from −6 to +6 dB and save your own presets.

Gemini xNC has no ads, requires no account, and does not request internet access.

## Noise mode values

Gemini xNC writes the selected mode to Bluetooth characteristic `da03` in service `d805`. On open it only reads this characteristic. After each mode or EQ change, the app reads the setting back from the earbuds to verify that it took effect.

| Value | Mode |
|---|---|
| `00` | Cancellation |
| `01` | Off (hidden in the official app) |
| `02` | Transparency |

## Equalizer

Gemini xNC writes four bytes per band to Bluetooth characteristic `da05`. The first two bytes set the gain and the last two specify the frequency.

| Band | Frequency bytes |
|---|---|
| 80 Hz | `50 00` |
| 125 Hz | `7D 00` |
| 400 Hz | `90 01` |
| 1250 Hz | `E2 04` |
| 4000 Hz | `A0 0F` |
| 8000 Hz | `40 1F` |

| Gain | Gain bytes |
|---|---|
| +6.0 dB | `00 06` |
| +1.0 dB | `00 01` |
| +0.5 dB | `80 00` |
| 0 dB | `00 00` |
| -0.5 dB | `80 FF` |
| -1.0 dB | `00 FF` |
| -6.0 dB | `00 FA` |

For example, setting the 125 Hz band to −0.5 dB gives `80 FF 7D 00`. The gain is `80 FF` and the frequency is `7D 00`.

### Preset levels in dB

| Preset | 80 Hz | 125 Hz | 400 Hz | 1250 Hz | 4000 Hz | 8000 Hz |
|---|---:|---:|---:|---:|---:|---:|
| Flat | 0 | 0 | 0 | 0 | 0 | 0 |
| News | 0 | 2.5 | 4 | 4 | 0 | 0 |
| Bass | 5 | 4 | 2.5 | -0.5 | 1 | -1 |
| Treble | 0 | 0 | 0 | -1 | 1 | 5.5 |
| Dynamic | 5.5 | -1 | -1 | -2 | -1 | 5.5 |
| Low-mid | -1.5 | 4 | 2.5 | -1.5 | 0.5 | 1.5 |

## Testing

All three modes and the equalizer were tested on a pair of Gemini II earbuds. Switching between the Bass and Flat presets produced an audible change in the sound. The EQ data format matches the Bluetooth traffic captured from the Devialet app and passes the protocol tests included in this repository.

A firmware update could change how the earbuds respond to these commands or remove support for them altogether. Use at your own risk.

## Building from source

Open the project in Android Studio and select **Run**, or build the debug APK from the project directory.

```sh
./gradlew assembleDebug
```

You only need a JDK to run the protocol tests.

```sh
mkdir -p build/t
javac -d build/t \
  app/src/main/java/app/geminixnc/Eq.java \
  app/src/main/java/app/geminixnc/Session.java \
  test/SessionTest.java
java -cp build/t app.geminixnc.SessionTest
```

### Building on NixOS

`shell.nix` provides JDK 17 and an Android SDK with platform 35 and build-tools 34 and 35. It accepts the Android SDK license and allows unfree packages for that shell only. Gradle still downloads itself and the Android Gradle plugin on the first run.

```sh
nix-shell --run './gradlew assembleDebug'
```

The APK lands in `app/build/outputs/apk/debug/`.

The user interface is written in HTML and CSS and is located in `app/src/main/assets`. [PROTOCOL.md](https://github.com/allen0x2a/gemini-xnc/blob/main/PROTOCOL.md) describes the Bluetooth messages exchanged between the app and the earbuds.

## A note for Devialet

Before releasing Gemini xNC, I contacted Devialet customer support to ask how to enable the earbuds' neutral mode, or to file it as a feature request. Instead, I was directed to Devialet's support chatbot, which offered no actionable guidance.

Devialet, if you’re reading this, please add an **Off** button. I’d happily retire that part of Gemini xNC.

## Credits

[andiparker’s gemini-anc](https://github.com/andiparker/gemini-anc), a macOS app for the Gemini II, inspired this project. Gemini xNC is an independent Android implementation with its own code.

Gemini xNC is unofficial and is neither affiliated with nor endorsed by Devialet.

## License

[MIT](https://github.com/allen0x2a/gemini-xnc/blob/main/LICENSE)
