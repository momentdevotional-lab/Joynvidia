# Nano

An open-source, privacy-first Android voice and screen assistant with Bring-Your-Own-Key (BYOK) LLM API support.

## Highlights
- **Custom 120fps Nano launch screen** with sonar ripple, spring-physics prism emblem, haptic lock, and adaptive prism icon.
- **Fast floating cursor** animated smoothly with `ValueAnimator` (`45–90 ms`) as soon as an action target is known, before window validation or tap/swipe dispatch, using `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE` and exact full-window inset coordinates.
- **Hybrid instant execution** — pre-indexed system & installed apps, alarms, device info, search, typing (`ACTION_SET_TEXT` + clipboard `ACTION_PASTE` fallback), and controls run immediately on-device without unnecessary AI waits.
- **Live barge-in conversation** — speak anytime even while Nano is scrolling or acting.
- **BYOK Multi-Provider Support**: NVIDIA NIM, Google Gemini, OpenRouter, Groq, OpenAI-compatible APIs, or any custom `https://` endpoint. API keys are stored encrypted in Android Keystore on your device.

## License & Attribution
Released under the MIT License (see `LICENSE`). Portions of the original Android accessibility service scaffold were adapted from open-source upstream work under the MIT / Apache-2.0 licenses.
