# nano

An open-source, privacy-first Android voice and screen assistant.

## Privacy
- Screen capture and voice recognition run **on your device**.
- No third-party or creator backend servers are contacted.
- Commands and on-demand screenshots are sent **only** to the AI provider API key you configure in the app (stored encrypted in Android Keystore on your device).

## Supported AI Providers
- **NVIDIA NIM**
- **Google Gemini**
- **OpenRouter**
- **Groq**
- **OpenAI**
- **Custom (any OpenAI-compatible `https://` endpoint)**

## Features
- Live **Test API key** button inside settings
- On-demand screen capture (`VirtualDisplay` detached when idle for smooth, lag-free performance)
- Half-duplex microphone & TTS echo guard with smooth backoff
- Spoken responses on commands with **Default**, **Male**, and **Female** voice options
- Visual moving cursor arrow before taps, clicks, long-presses, and swipes

## License
MIT License.
