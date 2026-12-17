# Tata OCR Translator

**Translate anything on your screen — while you browse, read manga, or play — without leaving the app you're in.**

Tata OCR Translator puts a small floating bubble over any app. Tap it, and the text on your screen is translated in place in a floating window you can move, resize, shrink, or park beside the original. Keep scrolling the page underneath; the translation stays where you put it.

## What it does

- **Floating bubble** over any app — tap to capture and translate the current screen in place.
- **Movable, resizable translation window**: drag it by its blue bar, shrink it right down, enlarge it, minimize it back to the bubble, or close it with the ✕ badge. Place it beside the original text and keep interacting with the app underneath — touches outside the window pass through.
- **On-device translation (ML Kit)** by default: free, private, works offline after the language pack downloads (first use of a new language needs internet once, ~30 MB).
- **Optional Gemini engine** with your own API key for higher-quality, context-aware translation of the whole screen in one request. After each translation Tata tells you how much quota it used, as a percentage of your daily limit. If Gemini fails or quota runs out, it falls back to ML Kit automatically.
- **Tap to stop** while it's working; a long timeout (60 s) so slow model downloads can finish.
- One launcher icon, opens straight to the floating translator.

## Use cases

- Reading manga, manhwa, or web novels in Japanese, Chinese, or Korean.
- Browsing foreign-language websites, forums, and social feeds.
- Playing games with untranslated menus, dialogue, or item descriptions.
- Shopping, travel, chat apps — anything with text you can't read.

## Install

1. Download the APK from Releases and install it (allow "install unknown apps" if Android asks).
2. Open **Tata OCR Translator**.
3. Grant **Display over other apps** when asked.
4. Enable the capture service: Settings → Accessibility → Downloaded apps → **TextGrab screen capture** → On.
   - If it's greyed out ("Restricted setting"), go to Settings → Apps → Tata OCR Translator → ⋮ → **Allow restricted settings**, then retry.
5. Tap **Start bubble**, open any app with foreign text, and tap the bubble.

## Permissions — and why

| Permission | Why |
|---|---|
| Display over other apps | Shows the floating bubble and translation window |
| Accessibility (screen capture) | Takes the screenshot that gets translated, only when you tap |
| Internet | Downloads ML Kit language packs; used by the optional Gemini engine |

## Privacy

- **ML Kit mode:** OCR and translation run entirely on your device. Screen content never leaves your phone.
- **Gemini mode (opt-in, your own key):** the recognized screen text is sent to Google for translation. Your API key is stored only on your device and is never logged or shared.
- No accounts, no analytics, no ads.

## Based on TextGrab

Tata OCR Translator is a fork of **[TextGrab](https://github.com/AhmetCanArslan/TextGrab)** by **Noah (notune)** and **AhmetCanArslan**, used under the MIT License. TextGrab provided the OCR/translation core; Tata adds the floating bubble, the movable/resizable overlay window, quota reporting, and the browsing/gaming workflow. All credit for the original app goes to its authors. The original copyright and license notices are kept in `LICENSE`.

## Build from source

Requirements: JDK 17, Android SDK (compileSdk 36, minSdk 26).

```sh
./gradlew :app:assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/`.

## Limitations

- Translation is one tap per screen — it does not continuously re-translate while you scroll (tap again after scrolling).
- OCR quality depends on text size and contrast; stylized game fonts can be hard to read.
- Gemini mode needs your own API key and internet; free-tier limits vary by model and account, so the quota percentage uses editable estimates.
- Android 8.0+ (API 26). Some heavily skinned ROMs may kill the floating service in the background — allow autostart / disable battery optimization for Tata if the bubble disappears.

## License

MIT — see `LICENSE`. Original work © Noah (notune) and AhmetCanArslan; Tata modifications under the same license.
