# Third-party code

| Component | Version | License | Use |
|---|---|---|---|
| [whisper.cpp](https://github.com/ggml-org/whisper.cpp) (with ggml) | v1.9.6 | MIT | On-device speech to text. Fetched at build time and linked into `libwhisper_jni.so`. |
| [Whisper model weights](https://huggingface.co/ggerganov/whisper.cpp) (`ggml-base-q5_1.bin`) | | MIT (OpenAI Whisper) | Downloaded by the app on the user's request, checked against a pinned SHA-256. Not shipped in the APK. |
