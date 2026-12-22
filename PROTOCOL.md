# Gemini II Bluetooth notes

GATT, over either link:

- **Classic Bluetooth (BR/EDR)** while the earbuds are connected for audio
- **Bluetooth LE** when they advertise, such as after the case is opened. The LE address rotates. Find them by Devialet's company ID `0x0258`; bytes 1 to 3 of its data are the last three bytes of the real address.

All UUIDs are `0000XXXX-0000-0000-6465-7669616c6574`.

Service `d805`:

| ID | Purpose | Format |
|---|---|---|
| `da03` | Noise mode | uint8: 0 cancellation, 1 off, 2 transparency |
| `da05` | EQ band | gain int16, then frequency uint16, both little-endian |
| `da10` | EQ band to read | uint8: 0 to 5 |
| `da0b` | EQ update in progress | uint8: 1 start, 0 end |

## Equalizer

Bands: 80, 125, 400, 1250, 4000 and 8000 Hz. Gain is dB x 256. The official app uses -6 to +6 dB in 0.5 dB steps; behavior outside that is unknown.

Example: 80 Hz at +5 dB is `00 05 50 00`.

- **One band:** write it to `da05`.
- **All bands:** write 1 to `da0b`, six bands to `da05`, then 0 to `da0b`.
- **Read:** write the band number to `da10`, then read `da05`. Repeat for each band.

The earbuds have no notion of presets. They only receive band levels, and they don't send notifications for EQ changes.

## Battery

Each part exposes the standard Battery Level characteristic `2a19` (uint8, percent)
inside its own service:

| Service | Part |
|---|---|
| `d801` | Left earbud |
| `d802` | Right earbud |
| `d803` | Case |

The standard Battery service `180f` also exists and carries a single overall level.
All of them notify on change once notifications are enabled on them in the usual
way (write `01 00` to the characteristic's `2902` descriptor).

The case has no radio of its own. The earbuds relay its level only while one of
them sits in the case; otherwise the case reads `00`, which is not a real level.
To tell the two apart, read `da0f` in service `d803`, one byte of flags:

| Bit | Meaning |
|---|---|
| 0 | Right earbud in the case |
| 1 | Left earbud in the case |
| 2 | Right earbud charging |
| 3 | Left earbud charging |
| 4 | Case charging |
