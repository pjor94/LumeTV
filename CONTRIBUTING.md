# Contribuire

Segnalazioni e contributi sono benvenuti. Per un problema di riproduzione, indica il canale, il modello del dispositivo, l’interfaccia usata (TV o smartphone), la versione Android e la versione di Lume TV. Evita di pubblicare URL di sessione o token nei log allegati.

## Documentazione e sito

Le [guide utente](docs/GUIDA-UTENTE.md) distinguono i comandi TV da quelli touch. Quando cambi un menu controlla entrambe le interfacce, i relativi screenshot e i testi della guida del sito. Usa dati dimostrativi quando acquisisci liste, profili e abbinamenti. Conserva gli identificatori delle sezioni già collegate.

Dal progetto esegui `python3 website/tools/check_docs.py` per verificare riferimenti locali, immagini, ancore e corrispondenza degli avvisi. La [guida del sito](website/tools/README.md) descrive anteprima locale, test e automazione. Il riquadro di download nel [README](README.md#scarica) viene generato dai dati della stabile. Lascia i due marcatori intatti.

## Ambiente di sviluppo

- JDK 17.
- Android SDK 36 e Build Tools 36.0.0.
- Python 3 per gli strumenti del catalogo, degli archivi sorgente e del sito.

Apri il progetto in Android Studio oppure configura `sdk.dir` nel file locale `local.properties`.

## Sito web

Per modificare il sito segui la [guida alla manutenzione](website/tools/README.md). Dalla radice del progetto puoi verificare gli strumenti e preparare un’anteprima locale con i dati inclusi nel repository. I comandi scrivono l’anteprima in `analysis/site-preview/` senza pubblicarla.

```sh
python3 -m unittest discover -s website/tools -p 'test_*.py'
python3 website/tools/build_releases.py --output analysis/site-preview
python3 website/tools/render.py --site analysis/site-preview
python3 website/tools/check_site.py analysis/site-preview
```

Apri `analysis/site-preview/index.html` e controlla navigazione, download e archivio delle versioni sia su desktop sia su uno schermo stretto.

## Verifiche

```sh
python3 tools/update_catalog.py --check
python3 -m unittest discover -s tools -p 'test_*.py'
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
```

I test ordinari non contattano le emittenti. I file in `test-fixtures/` sono campioni fissi. Il catalogo in `app/src/main/assets/` viene aggiornato separatamente.

### Catalogo dei servizi video

Esegui `./gradlew :app:testDebugUnitTest --tests '*OnlineIndex*Test' --tests '*OnlineCatalogTest' --tests '*PublicVodIndexTest' --tests '*VodTest' --tests '*UnifiedVideoScrollTest' --tests '*VideoServicePickerTest'`. Le prove usano risposte simulate e un database SQLite locale. Coprono l’aggiornamento automatico, le pagine incomplete, i cambi di profilo e lo scorrimento con telecomando e touch.

### wedotv in italiano

Usa `./gradlew :app:testDebugUnitTest --tests '*WedoVodTest' --tests '*OnlineServicesTest' --tests '*OnlineArtworkTest'` per verificare la selezione della lingua, la scoperta di serie e puntate, le fasce orarie, i profili e le locandine. I file `app/src/main/assets/wedotv-*.json` contengono i metadati iniziali, le identità note e il numero di episodi rilevato per serie. Non inserire URL di riproduzione o dati di sessione in questi file.

Su telefono e TV controlla che **Video → Servizi** mantenga le scelte del profilo dopo un aggiornamento. Aggiungi **wedotv** al filtro, prova un film e un episodio, poi verifica un titolo condiviso con un altro servizio. Controlla la lingua parlata anche quando l’unica traccia del flusso è etichettata in modo diverso dalla scheda. Disattiva il servizio durante la visione e verifica che la riproduzione si fermi.

### Nexo TV e HLS

Per verificare l’integrazione con risposte simulate esegui `./gradlew :app:testDebugUnitTest --tests '*NexoVodTest' --tests '*OnlineCatalogTest' --tests '*OnlineArtworkTest' --tests '*OnlineServicesTest'`. La ricerca avviene sull’indice locale. La sezione **Aggiunti di recente** usa la raccolta **Nuovi Arrivi** di Nexo TV.

Su TV e smartphone usa un profilo adulto senza account collegati. In **Video → Servizi** lascia selezionato solo **Nexo TV**, scegli **Mostra risultati**, cerca un film e salva la scheda nei preferiti. Prova il film e una puntata da **Stagioni ed episodi**. Controlla il primo fotogramma, l’audio, la pausa e lo spostamento nel video. Alla riapertura di Lume verifica che il preferito sia visibile e che i video di Nexo TV non compaiano in **Continua a guardare**.

Media3 riproduce il flusso HLS fornito dal servizio per la sessione ospite, inclusi eventuali spot inseriti dal server. L’integrazione non usa SDK pubblicitari e non invia telemetria di visione. Nelle segnalazioni ometti gli indirizzi dei flussi e i dati di sessione.

### Rakuten TV e Widevine

Per verificare richieste, errori e qualità senza contattare Rakuten esegui `./gradlew :app:testDebugUnitTest --tests '*Rakuten*' --tests '*OnlineDrmTest' --tests '*PlaybackOptionsTest'`. Il catalogo pubblico usa il profilo Web. Le dirette restano invariate.

Per film ed episodi gratuiti, su TV e telefono il primo POST a `/v3/avod/streamings` usa `device_identifier=andtv` e `player=andtv:DASH-CENC:WVM`. Solo se questo POST restituisce HTTP 400, Lume riprova una volta con `device_identifier=android` e `player=android:DASH-CENC:WVM`. HTTP 403 e 426 interrompono la riproduzione senza cambio di profilo. Lume richiede MPEG-DASH con Widevine nativo e sottotitoli VTT. Android negozia il livello di sicurezza. `RakutenProfile` usa versione e pacchetto della build e permette di omettere il pacchetto o aggiungere l’URL dello store.

La richiesta segue la risoluzione dello schermo fino a Full HD. Con **Automatica**, Media3 può passare prima a una risoluzione superiore se la rete lo consente. Verifica in **Audio e opzioni → Qualità video** la risoluzione in riproduzione, la scelta manuale e **Risparmio dati**. HD e Full HD dipendono anche dal flusso offerto e dal dispositivo.

Prova un film e un episodio in modalità ospite. Nelle build debug confronta in `LumePlayer` la qualità richiesta (`rakuten_request`), il limite del flusso scelto (`rakuten_offer`) e la risoluzione misurata (`rakuten_size`). Controlla l’eventuale secondo tentativo (`rakuten_offer_retry`), le chiavi (`drm_keys_loaded`), il primo fotogramma (`first_frame`) e l’avanzamento di audio e video. Nelle segnalazioni includi solo questi eventi e i codici di errore, senza URL, cookie o dati delle licenze.

### Collaudi con liste di prova

Per i collaudi sugli emulatori prepara anche l’APK di test con `./gradlew :app:assembleDebugAndroidTest`. Usa emulatori temporanei privi di dati personali. I test possono sostituire le liste e modificare le preferenze.

Per controllare la ripresa locale di Rakuten TV, installa le APK debug e AndroidTest su un emulatore temporaneo API 29 o successiva. Usa un profilo adulto senza account collegati e con **Guarda successivo** disattivato. In una cartella vuota crea un filmato sintetico DASH di 45 secondi e avvia il server locale.

```sh
ffmpeg -f lavfi -i testsrc2=size=320x180:rate=24 -t 45 -c:v libx264 -g 48 -f dash test.mpd
python3 -m http.server 8792 --bind 127.0.0.1
```

In un altro terminale imposta `SERIAL` e scegli `MODE=tv` o `MODE=phone`. Esegui le due fasi in processi distinti.

```sh
for phase in save reopen
do
  adb -s "$SERIAL" shell am instrument -w -e operation rakuten-player -e mode "$MODE" -e phase "$phase" -e fixtureRoot http://10.0.2.2:8792 it.lumetv.app.test/it.lumetv.app.home.HomeInspection
done
```

Controlla che i PID differiscano e che `savedMs` coincida nei due risultati. La seconda fase verifica che un errore simulato conservi la posizione, che **Riprendi** la riutilizzi e che **Ricomincia** riparta dall’inizio. Questo campione in chiaro verifica la ripresa locale. Per verificare la licenza servono prove separate con il servizio reale.

Per provare anche il dialogo tra una pagina JavaScript e il player nativo, copia `test-fixtures/rakuten-player.html` nella stessa cartella di `test.mpd`. Con il server ancora attivo esegui la fase dedicata.

```sh
adb -s "$SERIAL" shell am instrument -w -e operation rakuten-player -e mode "$MODE" -e phase bridge -e fixtureRoot http://10.0.2.2:8792 it.lumetv.app.test/it.lumetv.app.home.HomeInspection
```

Il test usa un protocollo di prova di Lume confinato all’APK AndroidTest. La pagina propone una sorgente esterna che il test deve rifiutare, poi il file DASH locale con partenza a 4 secondi. Attende gli stati del lettore e comanda pausa e ripresa. Controlla la sequenza `source rejected, load, play, pause, play, done` e l’avanzamento da `firstPositionMs` a `positionMs`. Questo controllo non usa il portale di Rakuten o il DRM.

Per le prestazioni di Video, `python3 tools/smoke_video_performance.py --adb /percorso/adb --phone emulator-5574 --tv emulator-5576 --output analysis/video-optimization/performance` compila le misure su 10.000, 50.000, 100.000 e 500.000 voci sintetiche. Richiede le APK Debug/AndroidTest già compilate e due emulatori temporanei `-read-only -no-snapshot`; rifiuta dispositivi fisici e sostituisce le liste solo nei simulatori. `--entries 10000 100000` limita i campioni. Separa importazione, primo indice, conteggio/pagina, ricerca e navigazione reale; confronta la precedente query Film sullo stesso database e verifica identici primi 50 ID e totale. Registra dieci cicli raccolta/scheda/ritorno, cache limitata e tempi dei frame. Non avvia alcuno stream. I tempi dei simulatori non sono una misura delle prestazioni di uno smartphone fisico; non sovrapporre collaudi sullo stesso emulatore.

Il confronto ricostruisce in TEMP anche la struttura e gli indici dei metadati precedenti: la preparazione della copia è registrata separatamente ed esclusa dal tempo delle query. `--reuse --entries 100000` ripete le misure sulla lista sintetica corrispondente già presente; l'importazione viene omessa e il controllo di un indice pronto è distinto dalla sua prima costruzione. La scansione iniziale usa un range rowid; i piani SQL nel report permettono di controllare che i blocchi non ripetano l'ordinamento della sorgente completa.

Per misurare il primo titolo selezionabile, aggiungi `--entries 200000` a `tools/smoke_video_performance.py`. Questo caso usa 120.000 film e 80.000 episodi in 1.000 gruppi. Misura l’apertura prima di attendere l’indice, controlla il pulsante **Guarda** nella scheda scelta e ripete quattro rientri. Registra separatamente importazione, preparazione dell’indice, ricerca e categorie. Verifica gli ordinamenti per anno anche alla posizione 100.000, i valori mancanti in coda e il numero di film che soddisfano più filtri. Sugli stessi emulatori ripeti con `--entries 200000 --reuse` per il riavvio e poi con `--entries 200000 --reuse --replace` per sostituire la lista cambiando il primo titolo. Scegli ogni volta una cartella di output diversa.

Per la biblioteca Video, compila Debug e AndroidTest ed esegui `python3 tools/smoke_video_library.py --adb /percorso/adb --phone emulator-5574 --tv emulator-5576 --video /percorso/video.mp4 --output analysis/video-library/native`, poi ripeti con `--font 1.3` e un output distinto. Richiede due emulatori temporanei `-read-only -no-snapshot` e rifiuta hardware fisico. Usa playlist, video e copertine originali sintetiche locali; le immagini di prova vengono preparate nella cache privata e non richiedono servizi esterni. Verifica struttura dell'app visibile, raccolte, griglie oltre i blocchi, schede, preferiti, riproduzione, ripresa e riavvio, ritorno, ricreazione, rotazione, stagioni, episodi, focus del telecomando anche durante gli aggiornamenti di avanzamento, immagini mancanti e sorgenti disattivate. Sostituisce le liste del pacchetto sui simulatori; non sovrapporre collaudi sullo stesso emulatore.

Per la voce Video nella barra principale, usa lo stesso comando con `--operation playlist-video-navigation` e un output distinto, con testo normale e `--font 1.3`. Verifica liste senza VOD, VOD oltre l'anteprima iniziale, ordine e selezione delle voci, assenza del vecchio collegamento in Canali, memoria della ricerca, ricreazione, rotazione, focus TV e ritorno a Canali quando scompare l'ultima sorgente VOD abilitata. Controlla inoltre dimensioni dei bersagli touch e integrità delle etichette nella barra smartphone a sei voci.

Per riconoscimento VOD e aggiornamento degli archivi, `python3 tools/smoke_vod_detection.py --adb /percorso/adb --phone emulator-5574 --tv emulator-5576 --video /percorso/video.mp4 --output analysis/vod-detection/native` installa le APK Debug/AndroidTest locali su due emulatori temporanei. Verifica la migrazione oltre l'anteprima, gli ID, preferiti e avanzamento, le modalità Prudente/Esteso, regole dei gruppi, salvataggio e scarto, ambito Kodi, disponibilità di Video e riproduzione di una voce VOD con durata `-1`. Ripeti con `--font 1.3` e un output distinto. Usa soltanto campioni e video sintetici locali, rifiuta hardware fisico e sostituisce le liste del pacchetto sui simulatori: richiede istanze temporanee `-read-only -no-snapshot`, senza collaudi sovrapposti sullo stesso dispositivo.

Per catalogo, filtri e Video, `python3 tools/smoke_continuous_catalog.py --adb /percorso/adb --phone emulator-5574 --tv emulator-5576 --video /percorso/video.mp4 --output analysis/catalog-ux/native` installa le APK Debug/AndroidTest su due emulatori temporanei e usa solo contenuti sintetici locali. Verifica 5.000 dirette e 650 VOD oltre l'anteprima, cache limitata, memoria della ricerca e della posizione, accesso D-pad ai filtri, pannelli canali, selettori nella stessa finestra, riproduzione e ritorno, ricreazione, rotazione e disponibilità condizionata di Video. Ripeti con `--font 1.3` e un output distinto. Rifiuta dispositivi fisici e cancella le liste del pacchetto sui simulatori: usa istanze temporanee `-read-only -no-snapshot` e non sovrapporre collaudi sullo stesso emulatore.

Per la capienza delle liste, `tools/smoke_large_playlists.py --adb /percorso/adb --phone emulator-5574 --tv emulator-5576 --video /percorso/video.mp4` richiede due emulatori temporanei con boot completato. Installa le APK Debug e AndroidTest compilate, azzera solo il pacchetto sui due simulatori e usa un file e un server HTTP sintetici locali. Verifica 500.000 voci per sorgente, un milione complessive, memoria del catalogo limitata, scorrimento, ricerca, gruppi, Video, preferiti, zapping, annullamento, aggiornamento, riavvio e testo al 130%. Rifiuta dispositivi fisici. Usa istanze `-read-only -no-snapshot` degli AVD con `TMPDIR` su un volume con spazio sufficiente: non è un comando per emulatori con dati da conservare. `--refresh-only` aggiorna le APK negli stessi simulatori e ripete un download e una riconciliazione completi da 500.000 voci. Report in `analysis/large-playlists-fix/native/`.

Per la gestione tramite pagine, compila `:app:assembleDebug` e `:app:assembleDebugAndroidTest` e installa entrambe le APK su un emulatore temporaneo. `python3 tools/smoke_playlist_pages.py --adb /percorso/adb --serial emulator-5570 --mode phone` verifica conservazione dei campi, salvataggio e scarto, header, errori e annullamento, guida, associazioni, eliminazione, tastiera e rotazione. Ripeti su TV con `--mode tv` e il relativo seriale per il focus D-pad; `--font 1.3` controlla il testo ingrandito. Usa solo dati sintetici locali, rifiuta hardware fisico e ripristina archivi e preferenze; report e schermate sono in `analysis/playlist-pages/`. Non eseguire collaudi contemporanei sullo stesso emulatore.

Per le liste personali usa `tools/smoke_personal_playlists.py --adb /percorso/adb --serial emulator-5570 --mode phone --video /percorso/video.mp4`, e ripeti su un emulatore Android TV con `--mode tv` e il suo seriale esplicito. Il comando rifiuta dispositivi fisici, usa M3U e video sintetici locali, verifica importazione, isolamento del catalogo, zapping dalla UI e dal servizio, aggiornamento senza riavvio, conservazione degli ID, disattivazione, riavvio del processo ed eliminazione. Ripristina dati e impostazioni precedenti, compresi gli archivi SQLite, e salva il report in `analysis/personal-playlists/`. `--file-only` prova il selettore documenti nativo sul telefono. HTTP richiede il consenso esplicito per sorgente anche nelle build debug.

`tools/smoke_playlist_compatibility.py --adb /percorso/adb --serial emulator-5570 --mode phone --video /percorso/video.mp4` verifica consenso e revoca HTTP, header di manifest e segmenti, licenze su un’origine distinta, annullamento, riavvio e una lista da 50.000 voci maggiore di 8 MiB, con aggiornamento degli URL e conservazione degli ID. Ripeti su un emulatore TV con `--mode tv` e un output distinto. Richiede FFmpeg per generare HLS e DASH/CENC dal video locale; le chiavi sono valori sintetici pubblici dello strumento. `--features-only` salta la lista grande. Nessuna emittente o licenza commerciale viene contattata. Report, richieste ridotte a esiti dei controlli, schermate e memoria sono in `analysis/playlist-compatibility/`. Usa emulatori temporanei, con APK debug installata, e non eseguire due collaudi contemporaneamente sullo stesso emulatore.

Il contratto del parser, la precedenza degli header, le forme ClearKey ammesse e la migrazione degli archivi sono descritti in [Liste personali](docs/personal-playlists.md).

Per i lotti A/B/C prepara anche `:app:assembleDebugAndroidTest` e installa l’APK debug e quella di test sull’emulatore esplicito. Esegui `python3 tools/smoke_playlist_abc.py --adb /percorso/adb --serial emulator-5570 --mode phone --video /percorso/video.mp4`, poi ripeti con il seriale TV e `--mode tv`. Il runner rifiuta hardware fisico. Verifica migrazione nativa, metadati per documento, include autenticati con redirect verso CDN, cache di loghi distinta per accesso, HLS AES-128 con header/query dedicati e 100.000 voci in dieci sorgenti. Una sorgente contiene 50.000 voci e supera 8 MiB. Verifica limiti, aggiornamento con ID/preferito conservati, ripristino del processo, ultimo canale e testo al 130%; ripristina file e impostazioni precedenti. Per le sole immagini di prova, il runner inietta un resolver locale nella propria istanza del repository loghi: il filtro degli indirizzi pubblici dell’app ordinaria resta attivo. Report e schermate sono in `analysis/personal-playlists-abc/`.

### Verifiche degli aggiornamenti e delle sorgenti

`UpdateInstallerTest` usa Robolectric e il parser APK di Android su API 27, 28, 29 e 35 per verificare gli aggiornamenti con la stessa firma e il rifiuto di una firma diversa. I piccoli campioni firmati sono in `test-fixtures/updates/`, insieme al manifest e alle istruzioni per rigenerarli. Alla prima esecuzione Robolectric scarica da Maven i framework Android necessari.

Per verificare i resolver con le emittenti:

```sh
./gradlew :app:testDebugUnitTest -PliveSources=true --rerun-tasks
```

I report vengono scritti in `app/build/reports/live-resolvers.json` (Rai e Mediaset) e `app/build/reports/live-la7-resolvers.json` (La7 e La7 Cinema). I test leggono manifest limitati e non richiedono licenze DRM. Eseguili con moderazione: disponibilità e limiti dei servizi possono variare.

Per controllare soltanto La7 e La7 Cinema:

```sh
./gradlew :app:testDebugUnitTest -PliveSources=true --tests 'it.lumetv.app.data.La7LiveResolverTest' --rerun-tasks
```

Per provare il parser su un file XMLTV/XZ già scaricato, aggiungi `-PguideFile=/percorso/guida.xz`. Non aggiungere l’intero feed al repository. La build debug include uno strumento di replay nativo; questo componente è escluso dalla release.

Per il collaudo della Guida su un emulatore Android TV usa `python3 tools/smoke_guide.py --adb /percorso/adb --serial emulator-5560 --video /percorso/video-sintetico.mp4`, con APK debug già installata. Il test prepara un catalogo e un palinsesto locali, riproduce soltanto il video sintetico e ripristina cache, preferenze e dimensione del testo al termine. Non usarlo su una TV fisica. Report e schermate vengono salvati in `analysis/guide-smoke/`.

Per Cosa guardare usa `python3 tools/smoke_discovery.py --adb /percorso/adb --serial emulator-5560 --video /percorso/video-sintetico.mp4`. Verifica la navigazione Focus, ricerca, preferiti, promemoria, riproduzione sintetica e ripristino con testo ingrandito. Anche questo test è riservato a un emulatore temporaneo e ripristina i dati al termine; i risultati sono in `analysis/discovery-smoke/`.

Per verificare aggiornamento dei programmi nel catalogo, stati accessibili, pressione di OK, animazioni disabilitate e testo ingrandito usa `python3 tools/smoke_ui.py --adb /percorso/adb --serial emulator-5560`. Richiede ImageMagick per confrontare il colore del pulsante durante la pressione. Non avvia dirette e ripristina dati e impostazioni al termine; report e schermate sono in `analysis/ui-smoke/`. Il test della Guida controlla anche la navigazione tra le righe dei comandi e il riutilizzo delle celle durante gli spostamenti.

Per l’uscita dall’app usa `python3 tools/smoke_exit.py --adb /percorso/adb --serial emulator-5560 --video /percorso/video-sintetico.mp4`. Verifica pulsante Esci, Back dalla Home, conferma, annullamento e ritorno dalla diretta sintetica. Usa soltanto un emulatore temporaneo con APK debug già installata; il test ripristina cache e preferenze al termine e salva i risultati in `analysis/exit-smoke/`.

Per l’interfaccia smartphone usa `python3 tools/smoke_mobile.py --adb /percorso/adb --serial emulator-5564 --video /percorso/video-sintetico.mp4`, con APK debug installata su un emulatore telefono temporaneo. Verifica riconoscimento automatico, navigazione touch, ricerca, preferiti, guida, avvisi, pausa, rotazione senza ricreare il player, elenco canali durante la diretta, collegamenti a caldo e scelta manuale dell’interfaccia. Ripristina cache, preferenze, rotazione e testo al termine; report e schermate sono in `analysis/mobile-smoke/`.

Per i popup degli aggiornamenti usa `python3 tools/smoke_updates.py --adb /percorso/adb --serial emulator-5560 --mode tv --video /percorso/video-sintetico.mp4 --output analysis/update-popup-tv`, con APK debug installata su un emulatore temporaneo. Su un emulatore telefono usa `--mode phone` e un percorso di output distinto. Il test usa metadati di aggiornamento fittizi salvati nella cache, verifica rinvio, riavvio, standby, cambio di interfaccia, diretta e finestre sovrapposte, e acquisisce il popup con testo normale e al 130%. Non scarica APK e ripristina dati e impostazioni al termine. I test JVM coprono anche l’intervallo di 30 minuti, l’attesa dopo gli errori e le pause di GitHub.

`InterfacePolicyTest` verifica la precedenza dei dispositivi TV, la selezione smartphone, il comportamento di tablet/box e l’override manuale. Il launcher pubblico resta `MainActivity`; inoltra gli stessi collegamenti a `TvActivity` o `MobileActivity`. Le Activity delle due UI non sono esportate.

## Catalogo e risorse

`python3 tools/update_catalog.py --refresh` aggiorna e valida la copia iniziale della playlist. Le risposte incomplete non sostituiscono quella salvata.

RSI La1 e RSI La2 sono escluse sia dal generatore del catalogo sia dall’app, anche alla lettura delle cache precedenti. Mantieni allineate le regole in `tools/update_catalog.py` e `core/src/main/kotlin/it/lumetv/core/CatalogPolicy.kt`. Il campione originale in `test-fixtures/` conserva le quattro voci per verificare che gli aggiornamenti le filtrino.

`python3 tools/generate_brand.py` rigenera i vettori Android e gli SVG in `docs/brand/`. Le PNG per la documentazione possono essere esportate con CairoSVG oppure con `sharp` e `node tools/export_brand_png.cjs`.

## Modifiche

Mantieni utilizzabili tutte le schermate con il telecomando. La diretta principale resta a tutto schermo; il catalogo e la guida possono mostrarne l’anteprima. Tutte le schermate e i controlli di sistema devono usare l’unico player del servizio Media3. Per una nuova integrazione, aggiungi test sul formato delle risposte e descrivi la prova eseguita sul dispositivo.

Gli adattamenti da altri progetti devono conservarne licenza e attribuzioni. I contributi a Lume TV vengono distribuiti con la licenza GPL-3.0-or-later del progetto.

Le release pubblicano l’APK firmata insieme ai sorgenti corrispondenti. Per configurare la firma e preparare una versione, segui [la procedura di pubblicazione](docs/RELEASE.md). Il workflow Android verifica i contributi senza usare le chiavi; il workflow Release firma e pubblica soltanto tag di versione, dopo il superamento delle verifiche.

## Licenze e archivi sorgente

Mantieni sincronizzati `THIRD_PARTY_NOTICES.md` e la copia in `app/src/main/assets/`; registra una data rilevante negli adattamenti GPL e nel changelog. Le licenze integrali sono in `app/src/main/assets/licenses/` e gli avvisi upstream in `DEPENDENCY_NOTICES.txt` nella stessa cartella. Non sostituire la GPLv2 con Classpath Exception di desugar con la sola GPLv3 dell’app.

Quando modifichi una dipendenza, genera `:app:writeReleaseDependencies` e riesamina licenza, avvisi e sorgenti prima di aggiornare `third_party/sources.lock.json`. Segui [third_party/README.md](third_party/README.md) per raccogliere i sorgenti e verificare il pacchetto completo. La verifica si interrompe se vengono omessi nuovi file non ancora aggiunti a Git.


## Collaudo radio, background e Picture in Picture

`tools/smoke_playback.py` usa due emulatori usa e getta, un video MP4 e un campione MP3 locali. Verifica catalogo radio, ricerca per città, preferiti, recenti, metadati ICY, ascolto a schermo spento oltre 30 secondi, controlli multimediali, PiP, modalità TV solo audio e arresto della riproduzione uscendo dalla UI TV. Ripristina cataloghi e preferenze alla fine e rifiuta dispositivi fisici. Il report e le schermate vengono salvati in `analysis/playback-smoke/`.

```sh
python3 tools/smoke_playback.py --adb /percorso/adb --phone emulator-5554 --tv emulator-5556 --video /percorso/video.mp4 --audio /percorso/audio.mp3
```

Il catalogo radio incluso si rigenera con `python3 tools/update_radio_catalog.py`. Il comando aggiorna anche la provenienza in `catalog/radio-source.json`; la cache scaricata sui dispositivi rimane separata dalla playlist TV. Il catalogo radio non viene esportato nel contratto AURA TV esistente.

`tools/smoke_mobile_options.py` verifica la pagina Opzioni su un emulatore smartphone: ritorno alla ricerca precedente, aggiornamento e persistenza dei valori, consenso AURA, accesso ad aggiornamenti e licenze, ricreazione del processo, testo al 130%, rotazione e mini player radio/TV. Usa gli stessi campioni locali e ripristina i dati dell’emulatore alla fine.

```sh
python3 tools/smoke_mobile_options.py --adb /percorso/adb --serial emulator-5554 --video /percorso/video.mp4 --audio /percorso/audio.mp3
```

`tools/smoke_tv_options.py` verifica la pagina Opzioni su un emulatore Android TV: navigazione con il telecomando e il menu superiore condiviso, ripristino del focus e della selezione, scelte CH+/CH− e AURA, testo al 130%, ricreazione del processo, ritorno alla guida e anteprima TV/radio. Controlla anche che la radio si interrompa uscendo dall’app TV. Ripristina i dati dell’emulatore e rifiuta dispositivi fisici.

```sh
python3 tools/smoke_tv_options.py --adb /percorso/adb --serial emulator-5556 --video /percorso/video.mp4 --audio /percorso/audio.mp3
```

`tools/smoke_tv_channel_switch.py` verifica la sequenza diretta → Indietro → altro canale → OK, l’anteprima del nuovo canale, la riapertura dello stesso canale e l’arresto uscendo dalla UI TV. Usa un video locale, ripristina i dati e accetta soltanto emulatori usa e getta.

```sh
python3 tools/smoke_tv_channel_switch.py --adb /percorso/adb --serial emulator-5554 --video /percorso/video.mp4
```

Per riprodurre anche lo Stop sintetico osservato sulla Bravia, compila il probe con il JDK e gli Android SDK Build Tools del progetto:

```sh
mkdir -p analysis/media-button-probe
javac --release 8 -classpath /percorso/sdk/platforms/android-36/android.jar -d analysis/media-button-probe tools/android/MediaButtonProbe.java
/percorso/sdk/build-tools/36.0.0/d8 --lib /percorso/sdk/platforms/android-36/android.jar --min-api 23 --output analysis/media-button-probe analysis/media-button-probe/MediaButtonProbe.class
python3 tools/smoke_tv_channel_switch.py --adb /percorso/adb --serial emulator-5554 --video /percorso/video.mp4 --media-button-dex analysis/media-button-probe/classes.dex --output analysis/tv-channel-switch-synthetic
```

Il probe viene eseguito come shell sull’emulatore e non entra nell’APK. Il test invia uno Stop senza timestamp e sorgente durante l’apertura lenta del secondo canale; verifica anche che Stop dopo l’apertura e Stop con un timestamp reale continuino a funzionare.

<a id="collaudare-collega-tv-e-smartphone"></a>

## Collaudare il telecomando e il collegamento tra TV e smartphone

Compila Debug e AndroidTest, poi usa due emulatori temporanei e un MP4 sintetico locale di almeno due minuti:

```sh
python3 tools/smoke_companion.py --adb /percorso/adb --phone emulator-5590 --tv emulator-5592 --video /percorso/video.mp4 --font 1.3 --output analysis/companion/native
```

Il runner rifiuta hardware fisico. Le reti degli emulatori sono isolate. L’inoltro TCP di adb trasporta la connessione TLS originale e mantiene attivi i controlli di identità e autorizzazione.

- Per l’abbinamento il test controlla la leggibilità e il rinnovo del QR monouso. La scansione autorizza subito il telefono. Con il codice manuale verifica il rifiuto e l’approvazione sulla TV, oltre al caso di codice errato.
- Dopo l’abbinamento il test copre i comandi del telecomando, la rotazione, l’invio di una lista, **Guarda sulla TV** e la chiusura e riapertura di Lume sul televisore.
- Per le autorizzazioni il test verifica accesso senza abbinamento, certificato diverso, credenziale cifrata, sessione obsoleta, ripetizione idempotente dei comandi e revoca.

Per la scoperta mDNS, la scansione con la fotocamera e il comportamento degli access point serve una prova sulla rete reale. Segui le [istruzioni di abbinamento](docs/GUIDA-SMARTPHONE-ANDROID.md#telecomando-e-collegamento-tv). Questi controlli dell’interfaccia restano fuori dalla CI.

## Collaudare backup e ripristino

Compila Debug e AndroidTest ed esegui il collaudo su due emulatori temporanei:

```sh
python3 tools/smoke_backup.py --adb /percorso/adb --phone emulator-5590 --tv emulator-5592 --font 1.3 --output analysis/backup/native
```

Ripeti con `--font 2.0` e una cartella distinta. Il runner rifiuta hardware fisico e sostituisce solo i dati dei simulatori. Verifica pagine native, contratti Android per creazione/apertura documenti, password discordanti o errate, selezione vuota, categorie e singole liste, conservazione dei dati presenti, riprese e archivi, ordine, nascosti, ripetizione senza duplicati, rotazione, focus TV e annullamento. L’APK AndroidTest contiene un’attività documenti fittizia, abilitata soltanto durante questo collaudo per la risoluzione degli intent sulle immagini TV; i monitor dell’instrumentation restituiscono file sintetici privati. L’attività non fa parte dell’APK dell’app.

I test JVM confrontano la derivazione PBKDF2 con il provider JDK e verificano autenticazione, manomissioni, troncamenti, formati futuri, percorsi estranei, identificativi duplicati, righe fuori limite, capienza e rollback dopo errore di commit. Il formato usa AES-256-GCM a blocchi autenticati, PBKDF2-HMAC-SHA256 con 600.000 iterazioni e lettura di record portabili, senza accettare database SQLite esterni. Sono previsti 2 GiB per archivio e dati espansi, 16 MiB per il manifesto, 2 MiB per riga e fino a 5.000 avanzamenti; restano i limiti delle liste personali. Il collaudo dell’interfaccia resta manuale e non viene aggiunto alla CI.

## Collaudare Video e continuità

Per il blocco Video e continuità, usa le APK Debug/AndroidTest e un MP4 sintetico locale di almeno due minuti:

```sh
python3 tools/smoke_video_library.py --adb /percorso/adb --phone emulator-5580 --tv emulator-5582 --video /percorso/video.mp4 --operation playlist-video-continuity --font 1.3 --output analysis/video-continuity/native
```

Il collaudo verifica visto/non visto, rimozione e ripristino da Continua, ripresa nello stesso player, precedenza delle modifiche manuali sui salvataggi tardivi, errore di apertura, fine episodio con conferma, tasto OK e seek sulla TV, passaggio di stagione, isolamento tra liste, azioni obsolete, schermo intero automatico su smartphone, rotazione e timer. Ripeti con `--font 2.0` e una cartella distinta. Richiede emulatori temporanei, sostituisce soltanto i loro dati e non aggiunge controlli UI alla CI.

## Collaudare canali e preferiti

Per il blocco preferiti e navigazione, compila le APK Debug/AndroidTest e usa due emulatori temporanei:

```sh
python3 tools/smoke_channel_personalization.py --adb /percorso/adb --phone emulator-5580 --tv emulator-5582
```

Verifica filtri rapidi, barra a quattro/cinque sezioni, preferiti oltre l’anteprima, trascinamento, D-pad, annullamento, canali nascosti e ripristino, radio e collegamento ai preferiti. `--count 100000` prova una lista grande; `--font 1.3` e `--font 2.0` controllano il testo ingrandito. Sostituisce i dati dei soli emulatori, rifiuta dispositivi fisici e ripristina la scala del testo. Report e schermate sono in `analysis/channel-personalization/`. Non eseguire altri collaudi sugli stessi emulatori contemporaneamente. Questi controlli restano manuali, fuori dalla CI.

## Collaudare opzioni di riproduzione e timer

`tools/smoke_playback_options.py` richiede `ffmpeg`, due emulatori temporanei e le APK Debug/AndroidTest compilate. Genera flussi HLS sintetici con due lingue audio, due risoluzioni e sottotitoli; verifica preferenze, selezioni temporanee, cambio di stream, navigazione, rotazione, timer e arresto dell'audio in background. La scadenza è abbreviata soltanto dall'APK di test tramite il runner protetto per emulatori. Non accetta dispositivi fisici e non modifica la CI. I cataloghi di prova sostituiscono i dati dei soli emulatori temporanei; la scala del testo viene ripristinata alla fine.

```sh
python3 tools/smoke_playback_options.py --adb /percorso/adb --phone emulator-5580 --tv emulator-5582
```

Usa `--font 1.3` o `--font 2.0` e una diversa cartella `--output` per verificare il testo ingrandito. Report e schermate vengono conservati nella cartella di output.

Con un timer attivo il servizio disabilita temporaneamente l'audio offload: la normale gestione del wake lock del player mantiene attiva la scadenza anche quando l'audio potrebbe essere riprodotto senza CPU. Annullare il timer ripristina la preferenza offload. La policy è verificata nei test; consumi e comportamento delle ottimizzazioni del produttore richiedono hardware fisico.

## Collaudare i launcher su emulatori

`tools/smoke_home_channels.py` rifiuta seriali diversi da `emulator-*`. Compila e installa sull’emulatore sia `:app:assembleDebug` sia `:app:assembleDebugAndroidTest`; il runner `HomeInspection` è presente solo nell’APK di test e controlla anche `Build.HARDWARE`. Ispeziona esclusivamente le righe preview appartenenti a Lume attraverso il provider reale, senza privilegi di root o modifiche alle autorizzazioni del dispositivo.

```sh
python3 tools/smoke_home_channels.py --adb "$ANDROID_HOME/platform-tools/adb" --serial emulator-5572 --video analysis/guide-fixture.mp4
python3 tools/smoke_home_channels.py --adb "$ANDROID_HOME/platform-tools/adb" --serial emulator-5570 --video analysis/guide-fixture.mp4 --phone
```

Il collaudo usa video e palinsesti sintetici locali, ripristina cache, preferenze e font scale, e verifica consenso, selezione, riavvio, ID persistenti, guida, rimozioni, ripristino e revoca. Il telefono verifica il fallback senza API Home. La verifica visuale di un launcher esterno, come Projectivy, richiede l’APK del relativo autore installata esclusivamente sull’emulatore. Il fatto che TvProvider accetti una pubblicazione non certifica la visibilità in ogni launcher.

Per il controllo manuale di Projectivy su emulatore, aggiungi `--projectivy-only --output analysis/home-launchers/projectivy-validation`: il server locale resta attivo mentre abiliti la riga e apri **TV Test 2** dal launcher. Invio verifica la sessione e ripristina i dati. Non abilitare accessibilità, root o accesso alle notifiche per questo collaudo; è sufficiente il permesso del launcher per leggere gli elenchi TV.

`python3 tools/smoke_continuous_catalog.py --adb /percorso/adb --phone emulator-5574 --tv emulator-5576 --video /percorso/video.mp4` verifica lo scorrimento nativo su due emulatori temporanei: 5.000 canali, 650 video e 300 gruppi, attraversamento dei blocchi in entrambe le direzioni, cache limitata, focus D-pad, riproduzione locale, ritorno dal player e selettori. Installa le APK Debug/AndroidTest locali e sostituisce solo i campioni nei simulatori; rifiuta hardware fisico. `--font 1.3 --output analysis/continuous-catalog/font-130` ripete il collaudo con testo ingrandito.
