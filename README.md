# Highlights28

Android appka na rýchle vyberanie highlightov z futbalového zápasu. Beží **lokálne**: video sa nikam nenahráva ani nekopíruje, číta sa priamo zo súboru v zariadení.

Počas pozerania dáš značku, appka vystrihne klip `čas − X s` až `čas + Y s` (default 15/15) a uloží ho do `Movies/Highlights28`. Ďalej ho editujéš v ľubovoľnom editore.

by [dvaosem](https://dvaosem.com)

## Funkcie

- **Projekty**: každé otvorené video je projekt (video + značky + názvy), ukladá sa automaticky. Nový projekt = otvoriť ďalšie video, uložené projekty sa vyberajú v Nastaveniach (premenovanie, mazanie s možnosťou Späť)
- **ZNAČKA** (tlačidlo v appke; hardvérové tlačidlá hlasitosti zostávajú na hlasitosť), názov cez rýchle čipy alebo ručne, okamžité Späť
- Landscape: video na celú obrazovku, dole tenká lišta; klik vľavo/vpravo na video = −/+ malý posun
- Export v samostatnom okne (názvy klipov, výber, samostatné klipy alebo jedno video)
- Sekundy pred/po: globálny default + úprava pri každej značke zvlášť
- Posun ±malý/±veľký (nastaviteľné), dvojtap na okraj videa, slider so značkami
- Rýchlosť 1× / 1.5× / 2× / 4×
- **Bulk export**: označíš značky, jedno tlačidlo, klipy sa strihajú vo fronte (foreground služba, beží aj so zhasnutým displejom)
- Voliteľné zlúčenie prekrývajúcich sa klipov
- Názvy klipov: `01_gol_12m34s.mp4`, `02_sanca_...`
- **Navrhnúť** značky zo zvuku (hvizd, hlasné úseky): lokálna analýza, návrhy potvrdíš alebo zahodíš
- **Galéria** exportovaných klipov (priečinok Movies/Highlights28/<projekt>), prehrávanie, zdieľanie, mazanie
- Záloha a obnova značiek a projektov do súboru, úvodné tipy, oneskorenie reakcie, predošlá/ďalšia značka, výber značiek podľa názvu
- Galéria: priečinky podľa projektov, premenovanie klipu, **úprava klipu** (orez a priblíženie; bez priblíženia aj bezstratne), v landscape ťah hore/dole = hlasitosť
- Samoaktualizácia z GitHub Releases: kontrola na pozadí každých ~6 h (Wi-Fi), v Nastaveniach sa dá vypnúť. Prvá aktualizácia cez appku si vypýta potvrdenie, ďalšie idú bez neho (Android 12+), a len keď appka nie je otvorená
- Pokračovanie od posledného času v projekte, tap na značku v slideri skočí na ňu, rýchle typy aj v landscape, vibrácia pri značke, zdieľanie klipov po exporte

## Strih

Bez prekódovania (`MediaExtractor` + `MediaMuxer`), takže je rýchly a bez straty kvality. Začiatok klipu sa zarovná na predchádzajúci keyframe: klip môže začať o 0–2 s skôr, nikdy neskôr.

## Build

Build robí GitHub Actions (`.github/workflows/build-apk.yml`), Android Studio netreba. Push do `main` vytvorí release `build-N` s `highlights28.apk`.

Najnovšie APK: https://github.com/dvaosem/highlights28/releases/latest/download/highlights28.apk

`app/debug.keystore` je v repe zámerne (verejný debug kľúč), vďaka čomu majú všetky buildy rovnaký podpis a nové APK sa inštaluje cez staré.

## Prvá inštalácia

1. Stiahni APK z odkazu vyššie a povoľ inštaláciu z neznámych zdrojov.
2. Ďalšie verzie ponúkne appka sama (lišta „Nová verzia“).

## Štruktúra

```
app/src/main/assets/index.html     UI (jednosúborová webová appka, SK/EN)
app/src/main/java/.../MainActivity.kt   WebView shell, streamovanie videa (HTTP Range), bridge
app/src/main/java/.../Clipper.kt        bezstratný strih klipu
app/src/main/java/.../ExportService.kt  fronta exportu (foreground služba)
app/src/main/java/.../UpdateManager.kt  aktualizácie z GitHub Releases
```

UI je súčasťou APK, takže zmena UI = nový build (push do `main`).

## Známe obmedzenia

- Pri 4× rýchlosti môže video trhať (záleží na zariadení a kodeku).
- Projekt sa vie znova otvoriť, kým má appka prístup k súboru; ak ho telefón stratí, appka si vypýta výber videa znova (značky ostanú).
- Písma Space Mono a Syne sa načítajú z internetu, offline sa použije systémové písmo.

## PWA (iOS / web)

Rovnaký `index.html` + `pwa/web.js` (most, ktorý nahrádza Android). Export a úpravy idú cez ffmpeg.wasm lokálne,
klipy sa ukladajú do IndexedDB (galéria v appke), zdieľanie cez zdieľací list. Nič sa nenahráva.
Build: `pwa/build.sh <verzia>` → `dist-pwa/`. CI pridá `highlights28-pwa.zip` do každého release.
Nasadenie: obsah zipu nahrať na statický HTTPS hosting (napr. `dvaosem.com/h28/`), na iPhone Safari → Zdieľať → Pridať na plochu.
Obmedzenia: video sa po zatvorení appky vyberá znova (marks sa pamätajú), počas exportu nechať appku otvorenú, tlačidlá priblíženia/presného strihu sú pomalšie (re-encode).
