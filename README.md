# Highlights28

Android appka na rýchle vyberanie highlightov z futbalového zápasu. Beží **lokálne**: video sa nikam nenahráva ani nekopíruje, číta sa priamo zo súboru v zariadení.

Počas pozerania dáš značku, appka vystrihne klip `čas − X s` až `čas + Y s` (default 15/15) a uloží ho do `Movies/Highlights28`. Ďalej ho editujéš v ľubovoľnom editore.

by [dvaosem](https://dvaosem.com)

## Funkcie

- Výber mp4 zo zariadenia, appka si pamätá naposledy otvorené video a jeho značky
- **ZNAČKA** (veľké tlačidlo alebo tlačidlo hlasitosti hore), názov cez rýchle čipy alebo ručne
- Sekundy pred/po: globálny default + úprava pri každej značke zvlášť
- Posun ±malý/±veľký (nastaviteľné), dvojtap na okraj videa, slider so značkami
- Rýchlosť 1× / 1.5× / 2× / 4×
- **Bulk export**: označíš značky, jedno tlačidlo, klipy sa strihajú vo fronte (foreground služba, beží aj so zhasnutým displejom)
- Voliteľné zlúčenie prekrývajúcich sa klipov
- Názvy klipov: `01_gol_12m34s.mp4`, `02_sanca_...`
- Samoaktualizácia z GitHub Releases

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
- Tlačidlá hlasitosti sú v appke prebraté na značkovanie (vypnúť sa dá v nastaveniach).
- Písma Space Mono a Syne sa načítajú z internetu, offline sa použije systémové písmo.
