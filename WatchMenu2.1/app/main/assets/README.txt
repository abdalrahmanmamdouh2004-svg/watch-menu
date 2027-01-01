Offline speech to text (Vosk), English.
1. Download https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip
2. Unzip it and rename the folder "vosk-model-small-en-us-0.15" to "model-en-us"
3. Put that folder here, next to this file: app/src/main/assets/model-en-us/
   (inside it: am, conf, graph, ivector, README ...)
Then build the APK. Without the folder the app still works and uses Google's recognizer as before.

Arabic (optional, same way): download https://alphacephei.com/vosk/models/vosk-model-ar-mgb2-0.4.zip (318 MB, Modern
Standard Arabic), unzip it, rename the folder to "model-ar" and put it here next to "model-en-us". The first Arabic
dictation after installing still uses Google (the model loads in the background); the next ones are offline.

Hindi (optional, same way): https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip (42 MB), unzip, rename the
folder to "model-hi" and put it here.

Pack 7 (english.pack) contains the original English word-completion and next-word dictionaries. Watch Replies always installs and verifies it alongside core.pack. The English keyboard and Latin glyphs continue to use the existing keyboard logic and shared core font.
