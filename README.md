# Video S8 — Super 8 Cine Camera za Android

Nativna Android kamera aplikacija (Kotlin + Camera2 API + OpenGL ES 3.0 + MediaCodec) dizajnirana za autentično snimanje **Super 8** filma u **4:3** formatu (`1440×1080`, H.264 @ 18 Mbps), kalibrirana prema analizi 12 izvornih Super 8 kadrova.

## Značajke

- **3 kalibrirane Super 8 filmske emulzije:**
  - **`K40 '76` (Kodachrome 40 / 1976 Reversal):** podignuta plavo-ljubičasta crna točka, izražene žute i crvene boje, meki 1970s zoom pad oštrine prema rubovima i mliječni *highlight bloom*.
  - **`50D ZLATNI` (Kodak Vision3 50D):** topli zlatno-jantarni tonovi, zemljane sjene, kremasto kompresirani *highlightsi* bez digitalnog izgaranja i bogato organsko zrno.
  - **`200T NY` (Kodak Vision3 200T/500T):** duboke baršunaste crne s maslinastim podtonom, prirodni tonovi kože, ciglasto-crveni naglasci i izražena crvenkasto-narančasta halacija.
- **Prava optička mekoća bez digitalnog izoštravanja:**
  - Camera2 API gasi hardverski sharpening (`EDGE_MODE_OFF`) i agresivno digitalno peglanje šuma (`NOISE_REDUCTION_MODE_MINIMAL`).
  - Višeprolazni OpenGL ES 3.0 shader dodaje blagi sferni *soft-focus* u centru, radijalno omekšavanje rubova, suptilnu lateralnu kromatsku aberaciju i dvofaznu halaciju/bloom.
- **Organsko grudano zrno filma:** prostorno korelirano zrno (~1.65–2.05 px *dye clouds*), najjače u srednjim tonovima (~80% luma, ~20% boja), sinkronizirano isključivo s filmskom kapijom (18 ili 24 fps).
- **4:3 format i okvir kapije:** prekidač između **čistog 4:3** i **Super 8 overscan okvira** (zaobljeni rubovi kapije + lijeva perforacija s narančasto-crvenim rubnim odsjajem).
- **Brzina kadra i zvuk:** izbor **18 FPS** (klasični Super 8) ili **24 FPS** (filmski), te izbor zvuka: **TRAKA** (real-time DSP filter 140 Hz–4 kHz + zasićenje magnetne trake + diskretni šum/motor), **MIC** (čisti mikrofon) ili **NIJEMO** (klasični nijemi Super 8).
- **Ručno podešavanje i optika:** slideri za zrno, mekoću leće, halaciju, podrhtavanje kapije (*gate weave* + *flicker*), ekspoziciju (`-2.0` do `+2.0 EV`), `W — T` power zoom i *tap-to-focus*.
- **Spremanje:** automatski spremi u `Movies/Video-S8/` preko Android `MediaStore` API-ja (kompatibilno s Android 10–17 / Xiaomi HyperOS bez zastarjelih storage dozvola).

## Kompajliranje

```bash
./gradlew testDebugUnitTest assembleDebug
```

Kompajlirani APK nalazi se na `app/build/outputs/apk/debug/app-debug.apk`.