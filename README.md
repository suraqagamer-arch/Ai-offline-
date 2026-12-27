# Offline AI Chat

An Android chatbot for Redmi A3 and other low-memory Android Go phones. Inference runs locally through llama.cpp on the CPU; the app does not request the Android Internet permission.

## Device and model compatibility

The Redmi A3's Helio G36 is 64-bit capable, but this model's Android userspace is 32-bit. This project builds **only `armeabi-v7a`**, so the APK can install on that userspace. It does not include arm64-v8a or GPU/Vulkan inference. The native build targets ARM NEON with `-mfpu=neon -mfloat-abi=softfp`, and disables host-native CPU tuning.

Recommended GGUF models:

- **SmolLM2-135M-Instruct**, Q4_K_M or Q8_0 (about 100 MB): fastest and most reliable starting point.
- **Qwen2.5-0.5B-Instruct**, Q4_K_M (about 350 MB): better answers, but slower.

Search Hugging Face for `SmolLM2-135M-Instruct GGUF` or `Qwen2.5-0.5B-Instruct GGUF`. Prefer small quantized files. Imports larger than 1.2 GB are blocked because they are likely to exceed memory available to a 32-bit process. The default context length is 1024 tokens.

## Build and download from a phone

1. Push this repository to GitHub on the `main` branch.
2. In the repository on GitHub, open **Actions**, select **Build Android APK**, then tap **Run workflow**. A push to `main` also starts a build.
3. Open the finished workflow run and download the `offline-ai-armeabi-v7a-apk` item in **Artifacts**. GitHub may ask you to sign in.
4. Open the downloaded APK on the phone. If Android blocks it, allow installation from this browser/files app in **Settings → Install unknown apps**, then open the APK again and install.

The workflow installs JDK 17, Android SDK and NDK 26.3, fetches llama.cpp at commit `7b923e60af99239b876f33c192b736623ab573cf`, and builds a release APK without requiring signing credentials. The artifact is available for 14 days.

## Run the app

Open **Models** and import a `.gguf` model through Android's file picker. The selected file is copied into app-private storage, so its original provider can be disconnected afterward. Tap **Load model**, then return to **Chat**. Use **Settings** to adjust context, CPU threads, temperature, top-k/top-p, repeat penalty, and the Study mode prompt. Chat messages are stored in a local Room database.

## Offline behavior and limitations

The Android manifest intentionally has no Internet permission. Chat generation works only after importing a compatible GGUF model. Android builds with the pinned llama.cpp API and CPU backend. No model is bundled because even the smallest recommended model would substantially increase APK size.
