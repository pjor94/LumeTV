# Spazio per le liste Video

Nella 0.17.0 le liste usano lo stesso formato compatto su Android TV, Google TV e smartphone.

## Se hai già una lista

1. Con un profilo adulto apri **Opzioni → Liste e spazio → Spazio utilizzato** sulla TV oppure **Opzioni → Spazio utilizzato** sul telefono. Controlla lo spazio libero e quanto occupa ogni lista. **Aggiorna misure** ricalcola le dimensioni dei file.
2. Se serve, usa **Svuota cache video**. Rimuove le immagini e le schede online di tutti i profili. Le associazioni manuali, i preferiti e i punti di ripresa restano salvati. Servirà una connessione per recuperare immagini e schede.
3. Premi **Ottimizza spazio**. L’app lavora in locale, una lista alla volta, partendo dalle più piccole. Puoi interrompere con **Indietro**. Per una lista che si sta aggiornando riprova al termine del rinnovo.
4. Controlla la misura finale. Le nuove importazioni usano già la compressione. Puoi aprire le liste delle versioni precedenti senza aspettare la conversione all’avvio.

### Se lo spazio è quasi esaurito

La vecchia lista resta disponibile finché la copia compatta con i suoi indici non è stata verificata. Per la conversione serve spazio libero per la nuova copia e i file temporanei. Nella prova sotto, la sola nuova copia richiedeva circa 356 MiB. Il valore varia con il contenuto. Se lo spazio è insufficiente, libera altro spazio sul dispositivo e riprova. Evita **Cancella dati** nelle impostazioni di Android perché elimina anche i dati personali dell’app.

## Scegliere i limiti

Il profilo di spazio vale per l’intero dispositivo. **Automatico** sceglie Risparmio sulle TV con meno di 1 GiB libero o fino a 8 GiB di spazio totale rilevato per i dati. Negli altri casi sceglie Bilanciato.

| Profilo | Immagini video | Schede online |
| --- | ---: | ---: |
| Risparmio | 16 MiB | 16 MiB |
| Bilanciato | 32 MiB | 32 MiB |
| Qualità | 64 MiB | 64 MiB |

Con limiti più bassi alcuni contenuti possono essere scaricati di nuovo più spesso. Dopo aver scelto Risparmio puoi ripetere l’ottimizzazione per applicare la compressione più intensa alle voci più grandi. Una lista già compatta può rimanere invariata. Le associazioni manuali sono protette e la ricompattazione del database delle schede può richiedere spazio libero aggiuntivo.

Il limite si applica separatamente alla cache delle immagini e a quella delle [schede online](tmdb.md#cache-e-impostazioni). Con **Bilanciato**, per esempio, ciascuna può occupare fino a 32 MiB. Le [liste personali](personal-playlists.md#limiti-e-salvataggio), gli indici, la guida TV e gli altri dati sono contabilizzati separatamente. Le misure dell’app si basano sui file che gestisce e possono differire dai totali di Android, che includono anche altri file e l’app installata.

## Come abbiamo misurato

Abbiamo confrontato le build di debug **0.15.0-beta.7** e **0.15.0-beta.8**. In entrambe abbiamo importato la stessa lista M3U sintetica con 120.000 film, 80.000 episodi e 1.000 gruppi su emulatori Android TV 14 e smartphone Android 15. Ogni voce include trama, cast e indirizzi di immagini. La tabella confronta la dimensione del database della lista a indicizzazione completata. Il file M3U di partenza e le immagini scaricate sono esclusi.

| Dispositivo | Beta.7 | Beta.8 | Riduzione |
| --- | ---: | ---: | ---: |
| TV | 735,93 MiB | 356,30 MiB | 51,6% |
| Smartphone | 735,89 MiB | 356,31 MiB | 51,6% |

Per ripetere la misura della beta.8 usa il codice del tag `v0.15.0-beta.8`. Con il codice attuale misurerai invece la versione in sviluppo. Prepara due emulatori dedicati, compila con `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest` ed esegui `python3 tools/smoke_video_performance.py --adb adb --phone SERIAL_TELEFONO --tv SERIAL_TV --entries 200000 --rich`. Il test sostituisce le liste di prova. Usa solo emulatori senza dati personali. Aggiungi `--reuse` per provare le riaperture e `--reuse --replace` per rinnovare la lista modificando un titolo.

La compressione riguarda le singole voci. Ricerca e ordinamenti consultano gli indici senza decomprimere tutto il catalogo. Nel rinnovo delle grandi liste l’app suddivide il lavoro sulla copia provvisoria per ridurre la dimensione del registro temporaneo di SQLite.
