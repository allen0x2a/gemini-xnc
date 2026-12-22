# Gemini xNC

Unofficial Android app for **Devialet Gemini II** earbuds: noise off, cancellation, transparency and a 6-band equalizer.

The earbuds have a neutral mode, with no cancellation and no transparency, that the official app doesn't show. This app adds it, which helps if noise cancellation gives you ear pressure.

Not affiliated with or endorsed by Devialet.

## Features

- Noise Cancellation fully Disabled, Transparency, and Noise Cancellation Enabled, switchable while music plays
- Six built-in EQ presets, six sliders (-6 to +6 dB) and your own saved presets
- Every change is read back from the earbuds to confirm it
- No account, no ads, no internet permission

## Requirements

- Android 12 or later
- Devialet Gemini II, paired with the phone. The first-generation Gemini is not supported.

## Use

1. Close the official Devialet app.
2. Connect the earbuds for audio.
3. Open Gemini xNC and allow **Nearby devices**.

Opening the app applies the last mode you chose, starting with Off. The earbuds may go back to cancellation after a trip to the case, so open the app again if they do.

## Status

Noise modes and the equalizer have been tested on real earbuds: the Bass and Flat presets audibly change the sound. The EQ format matches traffic captured from the official app and passes the tests here. A firmware update could change or remove any of this. Use at your own risk.

## Build

Open the folder in Android Studio and press Run, or:

```sh
./gradlew assembleDebug
```

Protocol tests need only a JDK:

```sh
mkdir -p build/t
javac -d build/t app/src/main/java/app/geminixnc/{Eq,Session}.java test/SessionTest.java
java -cp build/t app.geminixnc.SessionTest
```

The screen is plain HTML and CSS in `app/src/main/assets`. The Bluetooth format is described in [PROTOCOL.md](PROTOCOL.md).

## Credits

Inspired by [gemini-anc](https://github.com/andiparker/gemini-anc) by andiparker, a macOS app for the same earbuds, which documented the mode control. This is a separate project with its own code.

## License

[MIT](LICENSE)
