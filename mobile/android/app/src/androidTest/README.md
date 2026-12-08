# Android smoke-test audio

`assets/jfk-inaugural-sample.wav` contains the first 3.35 seconds of the [whisper.cpp v1.8.2 JFK sample](https://github.com/ggml-org/whisper.cpp/blob/v1.8.2/samples/jfk.wav), excerpted from U.S. President John F. Kennedy's public-domain inaugural address on January 20, 1961. The source is 16 kHz, mono, PCM16. Its SHA-256 is `59dfb9a4acb36fe2a2affc14bacbee2920ff435cb13cc314a08c13f66ba7860e`.

The test uses the application's pinned model download and validation. Gradle packages the sample in the instrumentation APK only.
